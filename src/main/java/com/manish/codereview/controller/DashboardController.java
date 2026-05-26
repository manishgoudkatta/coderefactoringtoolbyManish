package com.manish.codereview.controller;

import com.manish.codereview.model.User;
import com.manish.codereview.service.UserStoreService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.CookieValue;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ResponseBody;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

@Controller
public class DashboardController {

    @Autowired
    private UserStoreService userStoreService;

    @GetMapping("/")
    public String index(@CookieValue(value = "session", required = false) String session) {
        User user = userStoreService.getUserBySession(session);
        if (user != null) {
            return "forward:/static/dashboard.html";
        }
        return "forward:/static/index.html";
    }

    @GetMapping("/health")
    @ResponseBody
    public ResponseEntity<Map<String, Object>> health() {
        Map<String, Object> status = new HashMap<>();
        status.put("status", "healthy");
        status.put("service", "ai-pr-guardian-java");
        status.put("users", userStoreService.getAllUsersCount());
        return ResponseEntity.ok(status);
    }

    @GetMapping("/stats")
    @ResponseBody
    public ResponseEntity<Map<String, Object>> stats(@CookieValue(value = "session", required = false) String session) {
        User user = userStoreService.getUserBySession(session);
        List<Map<String, Object>> reviews = (user != null) ? user.getReviews() : userStoreService.getGlobalReviewHistory();

        Map<String, Object> metrics = new HashMap<>();
        if (reviews == null || reviews.isEmpty()) {
            metrics.put("total_reviews", 0);
            metrics.put("avg_score", 0);
            metrics.put("total_tokens", 0);
            metrics.put("total_issues", 0);
            return ResponseEntity.ok(metrics);
        }

        double totalScore = 0;
        int totalTokens = 0;
        int totalIssues = 0;

        for (Map<String, Object> r : reviews) {
            totalScore += ((Number) r.getOrDefault("score", 0)).doubleValue();
            totalTokens += ((Number) r.getOrDefault("tokens", 0)).intValue();
            totalIssues += ((Number) r.getOrDefault("total_issues", 0)).intValue();
        }

        metrics.put("total_reviews", reviews.size());
        metrics.put("avg_score", totalScore / reviews.size());
        metrics.put("total_tokens", totalTokens);
        metrics.put("total_issues", totalIssues);

        return ResponseEntity.ok(metrics);
    }

    @GetMapping("/reviews")
    @ResponseBody
    public ResponseEntity<List<Map<String, Object>>> reviews(@CookieValue(value = "session", required = false) String session) {
        User user = userStoreService.getUserBySession(session);
        List<Map<String, Object>> list = (user != null) ? user.getReviews() : userStoreService.getGlobalReviewHistory();
        
        // Reverse order is already maintained or can be explicitly done. 
        // We will just return the list copy
        List<Map<String, Object>> copy = new ArrayList<>(list);
        Collections.reverse(copy); // recent first if needed, matching reversed(reviews)
        return ResponseEntity.ok(list);
    }
}
