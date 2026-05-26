package com.manish.codereview.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.manish.codereview.model.ReviewCategory;
import com.manish.codereview.model.ReviewComment;
import com.manish.codereview.model.Severity;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Service
public class StaticAnalysisService {
    private static final Logger logger = LoggerFactory.getLogger(StaticAnalysisService.class);
    private final ObjectMapper objectMapper = new ObjectMapper();

    private record AddedLine(int originalLineNum, String content) {}

    public List<ReviewComment> runFlake8(String patch, String filepath) {
        List<AddedLine> addedLines = extractAddedLines(patch);
        if (addedLines.isEmpty()) {
            return new ArrayList<>();
        }

        StringBuilder codeContent = new StringBuilder();
        for (AddedLine line : addedLines) {
            codeContent.append(line.content()).append("\n");
        }

        Path tempFile = null;
        List<ReviewComment> comments = new ArrayList<>();
        try {
            tempFile = Files.createTempFile("flake8-", ".py");
            Files.writeString(tempFile, codeContent.toString());

            ProcessBuilder pb = new ProcessBuilder(
                    "flake8",
                    "--format=%(row)d:%(col)d:%(code)s:%(text)s",
                    tempFile.toAbsolutePath().toString()
            );

            Process process = pb.start();
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(process.getInputStream()))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    String[] parts = line.split(":", 4);
                    if (parts.length < 4) continue;

                    try {
                        int localLine = Integer.parseInt(parts[0]);
                        String codeId = parts[2];
                        String message = parts[3].trim();

                        // Map back to original line number
                        int originalLine = 1;
                        if (localLine > 0 && localLine <= addedLines.size()) {
                            originalLine = addedLines.get(localLine - 1).originalLineNum();
                        }

                        comments.add(new ReviewComment(
                                filepath,
                                originalLine,
                                Severity.low,
                                ReviewCategory.style,
                                message,
                                null,
                                "flake8:" + codeId
                        ));
                    } catch (NumberFormatException e) {
                        // ignore malformed line numbers
                    }
                }
            }
            process.waitFor();
        } catch (IOException e) {
            logger.warn("flake8 not found in PATH or failed to execute — skipping style analysis for {}", filepath);
        } catch (InterruptedException e) {
            logger.error("flake8 execution was interrupted", e);
            Thread.currentThread().interrupt();
        } finally {
            if (tempFile != null) {
                try {
                    Files.deleteIfExists(tempFile);
                } catch (IOException e) {
                    // ignore
                }
            }
        }
        return comments;
    }

    public List<ReviewComment> runBandit(String patch, String filepath) {
        List<AddedLine> addedLines = extractAddedLines(patch);
        if (addedLines.isEmpty()) {
            return new ArrayList<>();
        }

        StringBuilder codeContent = new StringBuilder();
        for (AddedLine line : addedLines) {
            codeContent.append(line.content()).append("\n");
        }

        Path tempFile = null;
        List<ReviewComment> comments = new ArrayList<>();
        try {
            tempFile = Files.createTempFile("bandit-", ".py");
            Files.writeString(tempFile, codeContent.toString());

            ProcessBuilder pb = new ProcessBuilder(
                    "bandit",
                    "-f", "json",
                    "-q",
                    tempFile.toAbsolutePath().toString()
            );

            Process process = pb.start();
            StringBuilder output = new StringBuilder();
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(process.getInputStream()))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    output.append(line);
                }
            }
            process.waitFor();

            if (output.length() > 0) {
                JsonNode root = objectMapper.readTree(output.toString());
                JsonNode results = root.get("results");
                if (results != null && results.isArray()) {
                    for (JsonNode issue : results) {
                        int localLine = issue.path("line_number").asInt(1);
                        String issueText = issue.path("issue_text").asText("Security issue detected");
                        String issueSeverity = issue.path("issue_severity").asText("MEDIUM");
                        String testId = issue.path("test_id").asText("unknown");

                        int originalLine = 1;
                        if (localLine > 0 && localLine <= addedLines.size()) {
                            originalLine = addedLines.get(localLine - 1).originalLineNum();
                        }

                        Severity severity = Severity.medium;
                        if ("HIGH".equalsIgnoreCase(issueSeverity)) {
                            severity = Severity.high;
                        } else if ("LOW".equalsIgnoreCase(issueSeverity)) {
                            severity = Severity.low;
                        }

                        comments.add(new ReviewComment(
                                filepath,
                                originalLine,
                                severity,
                                ReviewCategory.security,
                                issueText,
                                null,
                                "bandit:" + testId
                        ));
                    }
                }
            }
        } catch (IOException e) {
            logger.warn("bandit not found in PATH or failed to execute — skipping security analysis for {}", filepath);
        } catch (InterruptedException e) {
            logger.error("bandit execution was interrupted", e);
            Thread.currentThread().interrupt();
        } finally {
            if (tempFile != null) {
                try {
                    Files.deleteIfExists(tempFile);
                } catch (IOException e) {
                    // ignore
                }
            }
        }
        return comments;
    }

    private List<AddedLine> extractAddedLines(String patch) {
        List<AddedLine> result = new ArrayList<>();
        if (patch == null) return result;

        int currentLine = 0;
        Pattern linePattern = Pattern.compile("\\+(\\d+)");

        for (String line : patch.split("\\r?\\n")) {
            if (line.startsWith("@@")) {
                Matcher matcher = linePattern.matcher(line);
                if (matcher.find()) {
                    currentLine = Integer.parseInt(matcher.group(1)) - 1;
                }
            } else if (line.startsWith("+") && !line.startsWith("+++")) {
                currentLine++;
                result.add(new AddedLine(currentLine, line.substring(1)));
            } else if (!line.startsWith("-")) {
                currentLine++;
            }
        }
        return result;
    }
}
