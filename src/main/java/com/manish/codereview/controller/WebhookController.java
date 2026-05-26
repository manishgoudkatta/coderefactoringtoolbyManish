package com.manish.codereview.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.manish.codereview.service.ReviewEngineService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.List;
import java.util.Map;
import java.util.Set;

@RestController
@RequestMapping("/webhooks/github")
public class WebhookController {
    private static final Logger logger = LoggerFactory.getLogger(WebhookController.class);
    private final ObjectMapper objectMapper = new ObjectMapper();

    @Value("${github.webhook-secret:}")
    private String webhookSecret;

    @Value("${app.review-api-key:}")
    private String reviewApiKey;

    @Autowired
    private ReviewEngineService reviewEngineService;

    private static final Set<String> REVIEW_ACTIONS = Set.of("opened", "synchronize", "ready_for_review");

    @PostMapping("")
    public ResponseEntity<Map<String, String>> handleWebhook(
            @RequestBody byte[] rawBody,
            @RequestHeader(value = "X-Hub-Signature-256", required = false) String signature,
            @RequestHeader(value = "X-GitHub-Event", defaultValue = "") String event
    ) {
        if (!verifyGitHubSignature(webhookSecret, rawBody, signature)) {
            logger.warn("Webhook received with invalid signature");
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Invalid signature");
        }

        try {
            JsonNode payload = objectMapper.readTree(rawBody);
            String action = payload.path("action").asText("");
            logger.info("Webhook received: event={} action={}", event, action);

            if ("pull_request".equalsIgnoreCase(event) && REVIEW_ACTIONS.contains(action)) {
                JsonNode pr = payload.path("pull_request");
                JsonNode repo = payload.path("repository");

                String repoFullName = repo.path("full_name").asText();
                int prNumber = pr.path("number").asInt();
                String headSha = pr.path("head").path("sha").asText();
                Integer installationId = payload.has("installation") ? payload.path("installation").path("id").asInt() : null;

                logger.info("Queuing review for {} PR #{}", repoFullName, prNumber);

                // Run asynchronously in the background so GitHub doesn't time out (which has a 10s limit)
                reviewEngineService.runReview(repoFullName, prNumber, headSha, installationId);
            }

            return ResponseEntity.ok(Map.of("status", "ok"));

        } catch (Exception e) {
            logger.error("Failed to parse webhook payload: {}", e.getMessage());
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid payload");
        }
    }

    public record ActionTriggerPayload(
            String repo,
            int pr_number,
            String head_sha
    ) {}

    @PostMapping("/action")
    public ResponseEntity<Map<String, String>> handleActionTrigger(
            @RequestBody ActionTriggerPayload payload,
            @RequestHeader(value = "X-Api-Key", defaultValue = "") String apiKey
    ) {
        if (reviewApiKey != null && !reviewApiKey.isBlank() && !reviewApiKey.equals(apiKey)) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Invalid API key");
        }

        logger.info("Action trigger: reviewing {} PR #{}", payload.repo(), payload.pr_number());

        reviewEngineService.runReview(payload.repo(), payload.pr_number(), payload.head_sha(), null);

        return ResponseEntity.ok(Map.of("status", "review_queued"));
    }

    private boolean verifyGitHubSignature(String secret, byte[] body, String header) {
        if (secret == null || secret.isBlank()) {
            // If secret is not configured, pass verification (same behavior as Python if verification is ignored)
            return true;
        }
        if (header == null || header.isBlank()) return false;
        String[] parts = header.split("=", 2);
        if (parts.length < 2 || !"sha256".equalsIgnoreCase(parts[0])) return false;

        String signature = parts[1];
        try {
            SecretKeySpec signingKey = new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256");
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(signingKey);
            byte[] rawHmac = mac.doFinal(body);

            StringBuilder hexString = new StringBuilder();
            for (byte b : rawHmac) {
                String hex = Integer.toHexString(0xff & b);
                if (hex.length() == 1) hexString.append('0');
                hexString.append(hex);
            }

            return MessageDigest.isEqual(hexString.toString().getBytes(StandardCharsets.UTF_8), signature.getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            return false;
        }
    }
}
