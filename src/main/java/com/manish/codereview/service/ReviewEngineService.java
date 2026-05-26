package com.manish.codereview.service;

import com.manish.codereview.model.ReviewCategory;
import com.manish.codereview.model.ReviewComment;
import com.manish.codereview.model.Severity;
import com.manish.codereview.model.User;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Service
public class ReviewEngineService {
    private static final Logger logger = LoggerFactory.getLogger(ReviewEngineService.class);

    private static final Set<String> REVIEWABLE_EXTENSIONS = Set.of(
            ".py", ".js", ".jsx", ".ts", ".tsx",
            ".html", ".css", ".java", ".cpp", ".c", ".go", ".rs",
            ".rb", ".php", ".swift", ".kt", ".scala", ".sh"
    );

    private static final Map<Severity, String> SEVERITY_EMOJI = Map.of(
            Severity.critical, "🔴",
            Severity.high, "🟠",
            Severity.medium, "🟡",
            Severity.low, "🔵",
            Severity.info, "⚪"
    );

    private static final Map<String, String> VERDICT_EMOJI = Map.of(
            "EXCELLENT", "🟢",
            "GOOD", "🔵",
            "NEEDS_IMPROVEMENT", "🟡",
            "RISKY", "🟠",
            "CRITICAL", "🔴",
            "UNKNOWN", "⚪"
    );

    @Value("${github.token:}")
    private String githubToken;

    @Autowired
    private UserStoreService userStoreService;

    @Autowired
    private GitHubApiService gitHubApiService;

    @Autowired
    private StaticAnalysisService staticAnalysisService;

    @Autowired
    private LlmClientService llmClientService;

    @Async
    public void runReview(String repoFullName, int prNumber, String headSha, Integer installationId) {
        logger.info("⚡ Starting review for {} PR #{} (sha: {})", repoFullName, prNumber, headSha.substring(0, Math.min(headSha.length(), 8)));

        User repoOwner = userStoreService.findUserByRepo(repoFullName);
        String token = (repoOwner != null) ? repoOwner.getAccessToken() : githubToken;

        if (token == null || token.isBlank()) {
            logger.error("No token available for {} — cannot review PR", repoFullName);
            return;
        }

        String[] parts = repoFullName.split("/");
        if (parts.length < 2) {
            logger.error("Invalid repository name: {}", repoFullName);
            return;
        }
        String owner = parts[0];
        String repo = parts[1];

        try {
            // 1. Fetch PR files
            List<Map<String, Object>> files = gitHubApiService.getPrFiles(owner, repo, prNumber, token);
            List<Map<String, Object>> reviewableFiles = new ArrayList<>();
            for (Map<String, Object> file : files) {
                String filename = (String) file.getOrDefault("filename", "");
                boolean isReviewable = REVIEWABLE_EXTENSIONS.stream().anyMatch(filename::endsWith);
                if (isReviewable && file.containsKey("patch")) {
                    reviewableFiles.add(file);
                }
            }

            if (reviewableFiles.isEmpty()) {
                logger.info("No reviewable files found in PR #{}", prNumber);
                return;
            }

            // 2. Fetch project rules (RULES.md)
            String rulesMd = gitHubApiService.getFileContent(owner, repo, "RULES.md", headSha, token);

            List<ReviewComment> allComments = new ArrayList<>();
            List<Integer> fileScores = new ArrayList<>();
            List<Map<String, Object>> fileReports = new ArrayList<>();
            int totalTokens = 0;

            // 3. Per-file analysis (cap at 15 files)
            int limit = Math.min(reviewableFiles.size(), 15);
            for (int i = 0; i < limit; i++) {
                Map<String, Object> file = reviewableFiles.get(i);
                String patch = (String) file.get("patch");
                String filepath = (String) file.get("filename");

                List<ReviewComment> staticIssues = new ArrayList<>();
                if (filepath.endsWith(".py")) {
                    staticIssues.addAll(staticAnalysisService.runFlake8(patch, filepath));
                    staticIssues.addAll(staticAnalysisService.runBandit(patch, filepath));
                }

                LlmClientService.LlmReviewResponse response = llmClientService.reviewFileWithLlm(
                        filepath,
                        patch,
                        staticIssues,
                        rulesMd
                );

                allComments.addAll(staticIssues);
                allComments.addAll(response.comments());
                fileScores.add(response.fileScore());
                totalTokens += response.tokensUsed();

                Map<String, Object> report = new HashMap<>();
                report.put("file", filepath);
                report.put("score", response.fileScore());
                report.put("verdict", response.fileVerdict());
                report.put("summary", response.fileSummary());
                report.put("issues", staticIssues.size() + response.comments().size());
                report.put("static_issues", staticIssues.size());
                report.put("llm_issues", response.comments().size());
                fileReports.add(report);
            }

            // 4. Compute merge safety score
            long criticalCount = allComments.stream().filter(c -> c.severity() == Severity.critical).count();
            long highCount = allComments.stream().filter(c -> c.severity() == Severity.high).count();
            long mediumCount = allComments.stream().filter(c -> c.severity() == Severity.medium).count();
            long lowCount = allComments.stream().filter(c -> c.severity() == Severity.low).count();
            long infoCount = allComments.stream().filter(c -> c.severity() == Severity.info).count();

            double avgFileScore = fileScores.stream().mapToInt(Integer::intValue).average().orElse(80.0);
            int baseScore = (int) avgFileScore;
            int safetyScore = Math.max(0, baseScore - (int)(criticalCount * 20) - (int)(highCount * 10) - (int)(mediumCount * 3));

            // 5. Build GitHub review comments payload
            List<Map<String, Object>> ghComments = new ArrayList<>();
            for (ReviewComment comment : allComments) {
                // Find matching patch
                Map<String, Object> matchingFile = reviewableFiles.stream()
                        .filter(f -> comment.path().equals(f.get("filename")))
                        .findFirst()
                        .orElse(null);

                if (matchingFile == null) continue;
                String patch = (String) matchingFile.get("patch");

                Integer position = diffLineToPosition(patch, comment.line());
                if (position == null) continue;

                String emoji = SEVERITY_EMOJI.getOrDefault(comment.severity(), "⚪");
                StringBuilder body = new StringBuilder();
                body.append(emoji).append(" **[").append(comment.severity().name().toUpperCase()).append("] ")
                        .append(comment.category().name()).append("**\n\n");
                body.append(comment.message()).append("\n");

                if (comment.suggestion() != null && !comment.suggestion().isBlank()) {
                    body.append("\n**Suggestion:**\n```python\n").append(comment.suggestion()).append("\n```");
                }
                if (comment.rule() != null && !comment.rule().isBlank()) {
                    body.append("\n\n_Rule: `").append(comment.rule()).append("`_");
                }

                ghComments.add(Map.of(
                        "path", comment.path(),
                        "position", position,
                        "body", body.toString()
                ));
            }

            // 6. Build detailed markdown summary
            StringBuilder sb = new StringBuilder();
            String scoreBar = "🟩".repeat(safetyScore / 10) + "⬜".repeat(10 - (safetyScore / 10));

            String overallVerdict;
            if (safetyScore >= 80) {
                overallVerdict = "✅ **SAFE TO MERGE** — Code looks good overall";
            } else if (safetyScore >= 60) {
                overallVerdict = "⚠️ **REVIEW RECOMMENDED** — Some issues should be addressed";
            } else if (safetyScore >= 40) {
                overallVerdict = "🟡 **NEEDS IMPROVEMENT** — Several issues found that should be fixed";
            } else {
                overallVerdict = "🔴 **DO NOT MERGE** — Critical issues must be resolved first";
            }

            sb.append("## 🛡️ AI PR Guardian — In-Depth Review\n\n")
              .append("**Merge Safety Score: ").append(safetyScore).append("/100** ").append(scoreBar).append("\n\n")
              .append(overallVerdict).append("\n\n")
              .append("---\n\n")
              .append("### 📊 Issue Summary\n\n")
              .append("| Severity | Count |\n|----------|-------|\n")
              .append("| 🔴 Critical | ").append(criticalCount).append(" |\n")
              .append("| 🟠 High | ").append(highCount).append(" |\n")
              .append("| 🟡 Medium | ").append(mediumCount).append(" |\n")
              .append("| 🔵 Low | ").append(lowCount).append(" |\n")
              .append("| ⚪ Info | ").append(infoCount).append(" |\n")
              .append("| **Total** | **").append(allComments.size()).append("** |\n\n")
              .append("---\n\n")
              .append("### 📁 Per-File Analysis\n\n")
              .append("| File | Score | Verdict | Issues | Summary |\n")
              .append("|------|-------|---------|--------|---------|\n");

            for (Map<String, Object> fr : fileReports) {
                String v = (String) fr.get("verdict");
                String vEmoji = VERDICT_EMOJI.getOrDefault(v, "⚪");
                String sumText = (String) fr.get("summary");
                String truncatedSummary = sumText.length() > 100 ? sumText.substring(0, 100) + "..." : sumText;

                sb.append(String.format("| `%s` | %d/100 | %s %s | %d | %s |\n",
                        fr.get("file"), fr.get("score"), vEmoji, v, fr.get("issues"), truncatedSummary));
            }

            sb.append("\n---\n\n### 📝 Detailed File Reviews\n\n");

            for (Map<String, Object> fr : fileReports) {
                String v = (String) fr.get("verdict");
                String vEmoji = VERDICT_EMOJI.getOrDefault(v, "⚪");

                sb.append("<details>\n")
                  .append("<summary>").append(vEmoji).append(" <b>").append(fr.get("file")).append("</b> — ")
                  .append(fr.get("score")).append("/100 — ").append(v).append(" (").append(fr.get("issues")).append(" issues)</summary>\n\n")
                  .append(fr.get("summary")).append("\n\n")
                  .append("- Static analyzer issues: ").append(fr.get("static_issues")).append("\n")
                  .append("- AI-detected issues: ").append(fr.get("llm_issues")).append("\n\n")
                  .append("</details>\n\n");
            }

            sb.append("---\n\n")
              .append("| Metric | Value |\n|--------|-------|\n")
              .append("| Files reviewed | ").append(reviewableFiles.size()).append(" |\n")
              .append("| Total issues | ").append(allComments.size()).append(" |\n")
              .append("| Tokens used | ").append(totalTokens).append(" |\n\n")
              .append("*Powered by AI PR Guardian 🛡️*");

            String summaryMarkdown = sb.toString();

            // 7. Post review to GitHub
            gitHubApiService.postPrReview(owner, repo, prNumber, headSha, ghComments, summaryMarkdown, token);

            // 8. Log into history
            List<Map<String, Object>> commentsList = new ArrayList<>();
            for (ReviewComment rc : allComments) {
                commentsList.add(Map.of(
                        "path", rc.path(),
                        "line", rc.line(),
                        "severity", rc.severity().getValue(),
                        "category", rc.category().getValue(),
                        "message", rc.message(),
                        "suggestion", rc.suggestion() != null ? rc.suggestion() : "",
                        "rule", rc.rule() != null ? rc.rule() : ""
                ));
            }

            Map<String, Object> record = new HashMap<>();
            record.put("pr_number", prNumber);
            record.put("repo", repoFullName);
            record.put("score", safetyScore);
            record.put("verdict", overallVerdict);
            record.put("summary", summaryMarkdown);
            record.put("total_issues", allComments.size());
            record.put("critical", criticalCount);
            record.put("high", highCount);
            record.put("medium", mediumCount);
            record.put("low", lowCount);
            record.put("info", infoCount);
            record.put("tokens", totalTokens);
            record.put("files_reviewed", reviewableFiles.size());
            record.put("file_reports", fileReports);
            record.put("comments", commentsList);
            record.put("timestamp", Instant.now().toString());

            userStoreService.addReview((repoOwner != null) ? repoOwner.getLogin() : "global", record);
            logger.info("✅ Review complete for {} PR #{} — safety score: {}/100", repoFullName, prNumber, safetyScore);

        } catch (Exception e) {
            logger.error("❌ Review failed for {} PR #{}: {}", repoFullName, prNumber, e.getMessage(), e);
        }
    }

    private Integer diffLineToPosition(String patch, int targetLine) {
        if (patch == null) return null;
        int position = 0;
        int currentLine = 0;
        Pattern linePattern = Pattern.compile("\\+(\\d+)");

        for (String line : patch.split("\\r?\\n")) {
            if (line.startsWith("@@")) {
                Matcher matcher = linePattern.matcher(line);
                if (matcher.find()) {
                    currentLine = Integer.parseInt(matcher.group(1)) - 1;
                }
                position++;
            } else if (line.startsWith("+")) {
                currentLine++;
                position++;
                if (currentLine == targetLine) {
                    return position;
                }
            } else if (line.startsWith("-")) {
                position++;
            } else {
                currentLine++;
                position++;
            }
        }
        return null;
    }
}
