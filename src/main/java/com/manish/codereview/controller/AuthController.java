package com.manish.codereview.controller;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.manish.codereview.model.User;
import com.manish.codereview.service.UserStoreService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.*;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.view.RedirectView;

import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.*;

@Controller
@RequestMapping("/auth")
public class AuthController {
    private static final Logger logger = LoggerFactory.getLogger(AuthController.class);
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .build();

    @Value("${github.client-id:}")
    private String githubClientId;

    @Value("${github.client-secret:}")
    private String githubClientSecret;

    @Value("${app.url:http://localhost:8000}")
    private String appUrl;

    @Value("${github.webhook-secret:}")
    private String webhookSecret;

    @Autowired
    private UserStoreService userStoreService;

    @GetMapping("/login")
    public RedirectView login() {
        if (githubClientId == null || githubClientId.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "GitHub OAuth client ID is not configured.");
        }
        String scope = "repo read:user";
        String redirectUri = appUrl + "/auth/callback";
        String url = String.format("https://github.com/login/oauth/authorize?client_id=%s&scope=%s&redirect_uri=%s",
                githubClientId, scope, redirectUri);
        return new RedirectView(url);
    }

    @GetMapping("/callback")
    public RedirectView callback(@RequestParam(value = "code", defaultValue = "") String code, HttpServletResponse response) {
        if (code.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Missing authorization code");
        }

        try {
            // 1. Exchange code for access token
            Map<String, String> tokenPayload = Map.of(
                    "client_id", githubClientId,
                    "client_secret", githubClientSecret,
                    "code", code
            );
            String requestBody = objectMapper.writeValueAsString(tokenPayload);

            HttpRequest tokenRequest = HttpRequest.newBuilder()
                    .uri(URI.create("https://github.com/login/oauth/access_token"))
                    .header("Content-Type", "application/json")
                    .header("Accept", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(requestBody))
                    .build();

            HttpResponse<String> tokenResponse = httpClient.send(tokenRequest, HttpResponse.BodyHandlers.ofString());
            JsonNode tokenJson = objectMapper.readTree(tokenResponse.body());
            String accessToken = tokenJson.path("access_token").asText("");

            if (accessToken.isBlank()) {
                logger.error("OAuth token exchange failed: {}", tokenResponse.body());
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "OAuth failed: " + tokenJson.path("error_description").asText("Unknown error"));
            }

            // 2. Fetch user profile
            HttpRequest profileRequest = HttpRequest.newBuilder()
                    .uri(URI.create("https://api.github.com/user"))
                    .header("Authorization", "Bearer " + accessToken)
                    .header("Accept", "application/vnd.github+json")
                    .header("X-GitHub-Api-Version", "2022-11-28")
                    .GET()
                    .build();

            HttpResponse<String> profileResponse = httpClient.send(profileRequest, HttpResponse.BodyHandlers.ofString());
            JsonNode profileJson = objectMapper.readTree(profileResponse.body());

            String login = profileJson.path("login").asText("");
            String name = profileJson.path("name").asText(login);
            String avatarUrl = profileJson.path("avatar_url").asText("");

            // 3. Store user and session
            userStoreService.upsertUser(login, name, avatarUrl, accessToken);
            String sessionToken = userStoreService.createSession(login);

            logger.info("User logged in: {} ({})", login, name);

            // 4. Drop cookie securely with SameSite=Lax (necessary for cross-site OAuth redirects)
            response.setHeader("Set-Cookie", String.format("session=%s; Max-Age=%d; Path=/; HttpOnly; SameSite=Lax", sessionToken, 30 * 24 * 3600));

            return new RedirectView("/");

        } catch (Exception e) {
            logger.error("Failed handling oauth callback: {}", e.getMessage(), e);
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Authentication error: " + e.getMessage());
        }
    }

    @GetMapping("/logout")
    public RedirectView logout(@CookieValue(value = "session", required = false) String session, HttpServletResponse response) {
        userStoreService.removeSession(session);
        response.setHeader("Set-Cookie", "session=; Max-Age=0; Path=/; HttpOnly; SameSite=Lax");
        return new RedirectView("/");
    }

    @GetMapping("/me")
    @ResponseBody
    public ResponseEntity<Map<String, Object>> getMe(@CookieValue(value = "session", required = false) String session) {
        User user = userStoreService.getUserBySession(session);
        Map<String, Object> body = new HashMap<>();
        if (user == null) {
            body.put("logged_in", false);
            return ResponseEntity.ok(body);
        }

        body.put("logged_in", true);
        body.put("login", user.getLogin());
        body.put("name", user.getName());
        body.put("avatar_url", user.getAvatarUrl());
        body.put("repos", user.getRepos());
        return ResponseEntity.ok(body);
    }

    @GetMapping("/repos")
    @ResponseBody
    public ResponseEntity<List<Map<String, Object>>> getRepos(@CookieValue(value = "session", required = false) String session) {
        User user = userStoreService.getUserBySession(session);
        if (user == null) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Not logged in");
        }

        String token = user.getAccessToken();
        List<Map<String, Object>> repos = new ArrayList<>();
        int page = 1;

        try {
            while (true) {
                String url = String.format("https://api.github.com/user/repos?per_page=100&page=%d&sort=updated&affiliation=owner", page);
                HttpRequest request = HttpRequest.newBuilder()
                        .uri(URI.create(url))
                        .header("Authorization", "Bearer " + token)
                        .header("Accept", "application/vnd.github+json")
                        .header("X-GitHub-Api-Version", "2022-11-28")
                        .GET()
                        .build();

                HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
                if (response.statusCode() != 200) {
                    break;
                }

                List<Map<String, Object>> batch = objectMapper.readValue(response.body(), new TypeReference<List<Map<String, Object>>>() {});
                if (batch.isEmpty()) {
                    break;
                }

                for (Map<String, Object> r : batch) {
                    String fullName = (String) r.get("full_name");
                    repos.add(Map.of(
                            "full_name", fullName,
                            "name", r.get("name"),
                            "private", r.get("private"),
                            "language", r.get("language") != null ? r.get("language") : "",
                            "updated_at", r.get("updated_at") != null ? r.get("updated_at") : "",
                            "enabled", user.getRepos().contains(fullName)
                    ));
                }

                page++;
                if (batch.size() < 100) {
                    break;
                }
            }
            return ResponseEntity.ok(repos);

        } catch (Exception e) {
            logger.error("Failed to list repos: {}", e.getMessage(), e);
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "Failed listing repos: " + e.getMessage());
        }
    }

    @PostMapping("/repos/{owner}/{repo}/enable")
    @ResponseBody
    public ResponseEntity<Map<String, Object>> enableRepo(
            @PathVariable("owner") String owner,
            @PathVariable("repo") String repo,
            @CookieValue(value = "session", required = false) String session
    ) {
        User user = userStoreService.getUserBySession(session);
        if (user == null) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Not logged in");
        }

        String fullName = owner + "/" + repo;
        String token = user.getAccessToken();
        String webhookUrl = appUrl + "/webhooks/github";

        // Register the webhook on GitHub
        Map<String, Object> webhookPayload = Map.of(
                "name", "web",
                "active", true,
                "events", List.of("pull_request"),
                "config", Map.of(
                        "url", webhookUrl,
                        "content_type", "json",
                        "secret", webhookSecret,
                        "insecure_ssl", "0"
                )
        );

        try {
            if (webhookUrl.contains("localhost") || webhookUrl.contains("127.0.0.1")) {
                logger.info("⚡ Localhost environment detected — bypassing GitHub Webhook registration for repo {}", fullName);
                userStoreService.addRepo(user.getLogin(), fullName);
                return ResponseEntity.ok(Map.of("status", "enabled", "repo", fullName));
            }

            String requestBody = objectMapper.writeValueAsString(webhookPayload);

            // First check existing webhooks to avoid duplicates
            String listUrl = String.format("https://api.github.com/repos/%s/hooks", fullName);
            HttpRequest listRequest = HttpRequest.newBuilder()
                    .uri(URI.create(listUrl))
                    .header("Authorization", "Bearer " + token)
                    .header("Accept", "application/vnd.github+json")
                    .header("X-GitHub-Api-Version", "2022-11-28")
                    .GET()
                    .build();

            HttpResponse<String> listResponse = httpClient.send(listRequest, HttpResponse.BodyHandlers.ofString());
            boolean alreadyExists = false;

            if (listResponse.statusCode() == 200) {
                List<Map<String, Object>> hooks = objectMapper.readValue(listResponse.body(), new TypeReference<List<Map<String, Object>>>() {});
                for (Map<String, Object> hook : hooks) {
                    Map<String, Object> config = (Map<String, Object>) hook.get("config");
                    if (config != null && webhookUrl.equals(config.get("url"))) {
                        alreadyExists = true;
                        break;
                    }
                }
            }

            if (!alreadyExists) {
                HttpRequest createRequest = HttpRequest.newBuilder()
                        .uri(URI.create(listUrl))
                        .header("Authorization", "Bearer " + token)
                        .header("Accept", "application/vnd.github+json")
                        .header("X-GitHub-Api-Version", "2022-11-28")
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(requestBody))
                        .build();

                HttpResponse<String> createResponse = httpClient.send(createRequest, HttpResponse.BodyHandlers.ofString());
                if (createResponse.statusCode() != 200 && createResponse.statusCode() != 201) {
                    logger.error("Failed to create webhook: {} {}", createResponse.statusCode(), createResponse.body());
                    throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Could not create webhook on GitHub");
                }
            }

            userStoreService.addRepo(user.getLogin(), fullName);
            logger.info("User {} enabled repo {}", user.getLogin(), fullName);

            return ResponseEntity.ok(Map.of("status", "enabled", "repo", fullName));

        } catch (Exception e) {
            logger.error("Failed enabling repository: {}", e.getMessage(), e);
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Failed enabling repository: " + e.getMessage());
        }
    }

    @PostMapping("/repos/{owner}/{repo}/disable")
    @ResponseBody
    public ResponseEntity<Map<String, Object>> disableRepo(
            @PathVariable("owner") String owner,
            @PathVariable("repo") String repo,
            @CookieValue(value = "session", required = false) String session
    ) {
        User user = userStoreService.getUserBySession(session);
        if (user == null) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Not logged in");
        }

        String fullName = owner + "/" + repo;
        String token = user.getAccessToken();
        String webhookUrl = appUrl + "/webhooks/github";        try {
            if (webhookUrl.contains("localhost") || webhookUrl.contains("127.0.0.1")) {
                logger.info("⚡ Localhost environment detected — bypassing GitHub Webhook deletion for repo {}", fullName);
                userStoreService.removeRepo(user.getLogin(), fullName);
                return ResponseEntity.ok(Map.of("status", "disabled", "repo", fullName));
            }

            String listUrl = String.format("https://api.github.com/repos/%s/hooks", fullName);
            HttpRequest listRequest = HttpRequest.newBuilder()
                    .uri(URI.create(listUrl))
                    .header("Authorization", "Bearer " + token)
                    .header("Accept", "application/vnd.github+json")
                    .header("X-GitHub-Api-Version", "2022-11-28")
                    .GET()
                    .build();

            HttpResponse<String> listResponse = httpClient.send(listRequest, HttpResponse.BodyHandlers.ofString());
            if (listResponse.statusCode() == 200) {
                List<Map<String, Object>> hooks = objectMapper.readValue(listResponse.body(), new TypeReference<List<Map<String, Object>>>() {});
                for (Map<String, Object> hook : hooks) {
                    Map<String, Object> config = (Map<String, Object>) hook.get("config");
                    if (config != null && webhookUrl.equals(config.get("url"))) {
                        Number hookId = (Number) hook.get("id");
                        String deleteUrl = listUrl + "/" + hookId.longValue();
                        HttpRequest deleteRequest = HttpRequest.newBuilder()
                                .uri(URI.create(deleteUrl))
                                .header("Authorization", "Bearer " + token)
                                .header("Accept", "application/vnd.github+json")
                                .header("X-GitHub-Api-Version", "2022-11-28")
                                .DELETE()
                                .build();

                        httpClient.send(deleteRequest, HttpResponse.BodyHandlers.discarding());
                        break;
                    }
                }
            }

            userStoreService.removeRepo(user.getLogin(), fullName);
            logger.info("User {} disabled repo {}", user.getLogin(), fullName);

            return ResponseEntity.ok(Map.of("status", "disabled", "repo", fullName));

        } catch (Exception e) {
            logger.error("Failed disabling repository: {}", e.getMessage(), e);
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Failed disabling repository: " + e.getMessage());
        }
    }
}
