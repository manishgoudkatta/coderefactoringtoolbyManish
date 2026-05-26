package com.manish.codereview.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;

@Service
public class GitHubApiService {
    private static final Logger logger = LoggerFactory.getLogger(GitHubApiService.class);
    private static final String BASE_URL = "https://api.github.com";
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .build();

    private Map<String, String> getHeaders(String token) {
        return Map.of(
                "Authorization", "Bearer " + token,
                "Accept", "application/vnd.github+json",
                "X-GitHub-Api-Version", "2022-11-28"
        );
    }

    public List<Map<String, Object>> getPrFiles(String owner, String repo, int prNumber, String token) throws IOException, InterruptedException {
        String url = String.format("%s/repos/%s/%s/pulls/%d/files?per_page=100", BASE_URL, owner, repo, prNumber);
        
        HttpRequest.Builder builder = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .GET();
        
        getHeaders(token).forEach(builder::header);
        
        HttpResponse<String> response = httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200) {
            throw new IOException("Failed to fetch PR files from GitHub: " + response.statusCode() + " " + response.body());
        }

        return objectMapper.readValue(response.body(), new TypeReference<List<Map<String, Object>>>() {});
    }

    public String getFileContent(String owner, String repo, String path, String ref, String token) {
        String url = String.format("%s/repos/%s/%s/contents/%s?ref=%s", BASE_URL, owner, repo, path, ref);
        
        try {
            HttpRequest.Builder builder = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .GET();
            
            getHeaders(token).forEach(builder::header);
            
            HttpResponse<String> response = httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() == 404) {
                return "";
            }
            if (response.statusCode() != 200) {
                logger.warn("GitHub API error fetching file (code {}): {}", response.statusCode(), response.body());
                return "";
            }

            JsonNode json = objectMapper.readTree(response.body());
            String encodedContent = json.path("content").asText("").replaceAll("\\s", "");
            byte[] decodedBytes = Base64.getDecoder().decode(encodedContent);
            return new String(decodedBytes);
        } catch (Exception e) {
            logger.warn("Could not fetch {} from {}/{}: {}", path, owner, repo, e.getMessage());
            return "";
        }
    }

    public Map<String, Object> postPrReview(
            String owner,
            String repo,
            int prNumber,
            String commitSha,
            List<Map<String, Object>> comments,
            String body,
            String token
    ) throws IOException, InterruptedException {
        String url = String.format("%s/repos/%s/%s/pulls/%d/reviews", BASE_URL, owner, repo, prNumber);

        Map<String, Object> payload = Map.of(
                "commit_id", commitSha,
                "body", body,
                "event", "COMMENT",
                "comments", comments
        );

        String requestBody = objectMapper.writeValueAsString(payload);

        HttpRequest.Builder builder = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(requestBody));

        getHeaders(token).forEach(builder::header);

        HttpResponse<String> response = httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200 && response.statusCode() != 201) {
            throw new IOException("Failed to post PR review to GitHub: " + response.statusCode() + " " + response.body());
        }

        return objectMapper.readValue(response.body(), new TypeReference<Map<String, Object>>() {});
    }
}
