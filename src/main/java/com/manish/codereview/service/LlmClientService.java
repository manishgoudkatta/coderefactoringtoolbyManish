package com.manish.codereview.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.manish.codereview.model.ReviewCategory;
import com.manish.codereview.model.ReviewComment;
import com.manish.codereview.model.Severity;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

@Service
public class LlmClientService {
    private static final Logger logger = LoggerFactory.getLogger(LlmClientService.class);
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .build();

    @Value("${llm.provider:groq}")
    private String llmProvider;

    @Value("${llm.groq-api-key:}")
    private String groqApiKey;

    @Value("${llm.openai-api-key:}")
    private String openaiApiKey;

    @Value("${llm.model:llama-3.3-70b-versatile}")
    private String llmModel;

    public record LlmReviewResponse(
            List<ReviewComment> comments,
            int fileScore,
            int tokensUsed,
            String fileVerdict,
            String fileSummary
    ) {}

    private static final String SYSTEM_PROMPT = """
You are a world-class senior software engineer performing an in-depth pull request review.
You will receive: a file path, the full diff patch, static analyzer findings, and optional project-specific RULES.

Perform a THOROUGH review covering ALL of the following areas:

1. **Bug Risk** — logic errors, off-by-one, null/undefined access, race conditions, incorrect return values
2. **Security** — injection, hardcoded secrets, unsafe deserialization, missing auth checks, XSS, CSRF
3. **Error Handling** — missing try/catch, bare except, unhandled edge cases, silent failures
4. **Performance** — N+1 queries, unnecessary loops, blocking calls, memory leaks, missing caching
5. **Readability** — unclear naming, overly complex logic, missing type hints, magic numbers
6. **Best Practices** — SOLID violations, code duplication, missing validation, deprecated API usage
7. **Testing** — missing test coverage, untestable code, hardcoded test data

For EACH issue found, provide a specific, actionable comment with a concrete suggestion.

Respond ONLY with a JSON object matching this schema:
{
  "comments": [
    {
      "line": <int, the line number in the NEW file>,
      "severity": "critical|high|medium|low|info",
      "category": "bug_risk|security|readability|performance|tests|style",
      "message": "<detailed explanation of the issue and WHY it matters>",
      "suggestion": "<concrete improved code snippet or fix>"
    }
  ],
  "file_score": <int 0-100, higher = safer to merge>,
  "file_verdict": "<one of: EXCELLENT|GOOD|NEEDS_IMPROVEMENT|RISKY|CRITICAL>",
  "file_summary": "<2-3 sentence explanation of the overall file quality, what's good, what needs work>"
}

IMPORTANT RULES:
- Be thorough — review EVERY meaningful line of code, not just obvious issues
- Provide at least 1-2 comments even for good code (can be 'info' severity praise)
- The file_summary MUST explain what the file does well AND what needs improvement
- Do NOT repeat issues already caught by static analyzers unless you have additional context
- Focus on issues that a human reviewer would catch in a real code review""";

    public LlmReviewResponse reviewFileWithLlm(
            String filepath,
            String patch,
            List<ReviewComment> analyzerIssues,
            String rulesMd
    ) {
        // Cap patch length to avoid token limits
        String shortPatch = patch.length() > 8000 ? patch.substring(0, 8000) : patch;
        String rules = (rulesMd != null && !rulesMd.isBlank()) ? rulesMd : "No RULES.md found.";
        if (rules.length() > 1500) rules = rules.substring(0, 1500);

        String analyzerJson;
        try {
            analyzerJson = objectMapper.writeValueAsString(analyzerIssues);
        } catch (Exception e) {
            analyzerJson = "[]";
        }
        if (analyzerJson.length() > 3000) analyzerJson = analyzerJson.substring(0, 3000);

        String userContent = String.format("""
File: %s

Patch (full diff):
```
%s
```

Static analyzer findings (JSON):
%s

Project RULES:
%s
""", filepath, shortPatch, analyzerJson, rules);

        String apiUrl;
        String apiKey;
        String modelName;

        if ("openai".equalsIgnoreCase(llmProvider)) {
            apiUrl = "https://api.openai.com/v1/chat/completions";
            apiKey = openaiApiKey;
            modelName = "gpt-4o-mini";
        } else {
            // Default to groq
            apiUrl = "https://api.groq.com/openai/v1/chat/completions";
            apiKey = groqApiKey;
            modelName = llmModel;
        }

        if (apiKey == null || apiKey.isBlank()) {
            logger.error("LLM API Key is missing for provider {}", llmProvider);
            return new LlmReviewResponse(new ArrayList<>(), 80, 0, "UNKNOWN", "LLM key is not configured.");
        }

        try {
            // Build the JSON payload using Jackson
            ObjectNode root = objectMapper.createObjectNode();
            root.put("model", modelName);
            root.put("max_tokens", 4000);
            
            ObjectNode responseFormat = objectMapper.createObjectNode();
            responseFormat.put("type", "json_object");
            root.set("response_format", responseFormat);

            ArrayNode messages = objectMapper.createArrayNode();
            
            ObjectNode systemMessage = objectMapper.createObjectNode();
            systemMessage.put("role", "system");
            systemMessage.put("content", SYSTEM_PROMPT);
            messages.add(systemMessage);

            ObjectNode userMessage = objectMapper.createObjectNode();
            userMessage.put("role", "user");
            userMessage.put("content", userContent);
            messages.add(userMessage);

            root.set("messages", messages);

            String requestBody = objectMapper.writeValueAsString(root);

            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(apiUrl))
                    .header("Content-Type", "application/json")
                    .header("Authorization", "Bearer " + apiKey)
                    .POST(HttpRequest.BodyPublishers.ofString(requestBody))
                    .timeout(Duration.ofSeconds(45))
                    .build();

            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());

            if (response.statusCode() != 200) {
                logger.error("LLM API returned error (code {}): {}", response.statusCode(), response.body());
                return new LlmReviewResponse(new ArrayList<>(), 80, 0, "UNKNOWN", "LLM service error: " + response.statusCode());
            }

            JsonNode responseJson = objectMapper.readTree(response.body());
            String responseText = responseJson.path("choices").path(0).path("message").path("content").asText();
            int totalTokens = responseJson.path("usage").path("total_tokens").asInt(0);

            JsonNode reviewData = objectMapper.readTree(responseText);

            List<ReviewComment> comments = new ArrayList<>();
            JsonNode commentsNode = reviewData.path("comments");
            if (commentsNode.isArray()) {
                for (JsonNode c : commentsNode) {
                    try {
                        comments.add(new ReviewComment(
                                filepath,
                                c.path("line").asInt(1),
                                Severity.fromString(c.path("severity").asText("medium")),
                                ReviewCategory.fromString(c.path("category").asText("readability")),
                                c.path("message").asText("LLM review comment"),
                                c.path("suggestion").isNull() ? null : c.path("suggestion").asText(),
                                "llm"
                        ));
                    } catch (Exception e) {
                        logger.warn("Skipping malformed LLM comment node in {}: {}", filepath, e.getMessage());
                    }
                }
            }

            int score = reviewData.path("file_score").asInt(80);
            String verdict = reviewData.path("file_verdict").asText("GOOD");
            String summary = reviewData.path("file_summary").asText("No summary provided.");

            return new LlmReviewResponse(comments, score, totalTokens, verdict, summary);

        } catch (IOException | InterruptedException e) {
            logger.error("LLM review request failed for {}: {}", filepath, e.getMessage());
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            return new LlmReviewResponse(new ArrayList<>(), 80, 0, "UNKNOWN", "Review failed: " + e.getMessage());
        }
    }
}
