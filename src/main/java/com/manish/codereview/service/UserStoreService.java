package com.manish.codereview.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.manish.codereview.model.User;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import jakarta.annotation.PostConstruct;
import java.io.File;
import java.io.IOException;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

@Service
public class UserStoreService {
    private static final Logger logger = LoggerFactory.getLogger(UserStoreService.class);
    private static final File DATA_FILE = new File("data/users.json");

    private final ObjectMapper objectMapper = new ObjectMapper()
            .enable(SerializationFeature.INDENT_OUTPUT);

    private final Map<String, User> users = new ConcurrentHashMap<>();
    private final Map<String, String> sessions = new ConcurrentHashMap<>();
    private final List<Map<String, Object>> globalReviewHistory = Collections.synchronizedList(new ArrayList<>());

    @PostConstruct
    public void init() {
        load();
    }

    private synchronized void load() {
        if (DATA_FILE.exists()) {
            try {
                Map<String, Object> data = objectMapper.readValue(DATA_FILE, new TypeReference<Map<String, Object>>() {});
                if (data.containsKey("users")) {
                    Map<String, Object> usersMap = (Map<String, Object>) data.get("users");
                    for (Map.Entry<String, Object> entry : usersMap.entrySet()) {
                        User user = objectMapper.convertValue(entry.getValue(), User.class);
                        users.put(entry.getKey(), user);
                        // Hydrate global reviews from loaded user reviews
                        if (user.getReviews() != null) {
                            globalReviewHistory.addAll(user.getReviews());
                        }
                    }
                }
                // Sort global reviews by timestamp descending
                globalReviewHistory.sort((r1, r2) -> {
                    String t1 = (String) r1.getOrDefault("timestamp", "");
                    String t2 = (String) r2.getOrDefault("timestamp", "");
                    return t2.compareTo(t1);
                });
                logger.info("Loaded {} users from disk", users.size());
            } catch (Exception e) {
                logger.warn("Could not load users from disk: {}", e.getMessage());
            }
        }
    }

    private synchronized void save() {
        try {
            File parent = DATA_FILE.getParentFile();
            if (parent != null && !parent.exists()) {
                parent.mkdirs();
            }
            Map<String, Object> wrapper = new HashMap<>();
            wrapper.put("users", users);
            objectMapper.writeValue(DATA_FILE, wrapper);
        } catch (IOException e) {
            logger.error("Failed to save users to disk: {}", e.getMessage());
        }
    }

    public String createSession(String login) {
        String token = UUID.randomUUID().toString().replace("-", "") + UUID.randomUUID().toString().replace("-", "");
        sessions.put(token, login);
        return token;
    }

    public User getUserBySession(String token) {
        if (token == null) return null;
        String login = sessions.get(token);
        if (login != null) {
            return users.get(login);
        }
        return null;
    }

    public void removeSession(String token) {
        if (token != null) {
            sessions.remove(token);
        }
    }

    public synchronized User upsertUser(String login, String name, String avatarUrl, String accessToken) {
        User user = users.get(login);
        String now = Instant.now().toString();
        if (user != null) {
            user.setAccessToken(accessToken);
            user.setName(name);
            user.setAvatarUrl(avatarUrl);
            user.setLastLogin(now);
        } else {
            user = new User(login, name, avatarUrl, accessToken, now, now);
            users.put(login, user);
        }
        save();
        return user;
    }

    public synchronized void addRepo(String login, String repoFullName) {
        User user = users.get(login);
        if (user != null && !user.getRepos().contains(repoFullName)) {
            user.getRepos().add(repoFullName);
            save();
        }
    }

    public synchronized void removeRepo(String login, String repoFullName) {
        User user = users.get(login);
        if (user != null && user.getRepos().contains(repoFullName)) {
            user.getRepos().remove(repoFullName);
            save();
        }
    }

    public synchronized void addReview(String login, Map<String, Object> review) {
        // Add to global history
        globalReviewHistory.add(0, review);
        if (globalReviewHistory.size() > 200) {
            globalReviewHistory.remove(globalReviewHistory.size() - 1);
        }

        // Add to user history
        User user = users.get(login);
        if (user != null) {
            if (user.getReviews() == null) {
                user.setReviews(new ArrayList<>());
            }
            user.getReviews().add(review);
            if (user.getReviews().size() > 50) {
                user.setReviews(user.getReviews().subList(user.getReviews().size() - 50, user.getReviews().size()));
            }
            save();
        }
    }

    public User findUserByRepo(String repoFullName) {
        for (User user : users.values()) {
            if (user.getRepos() != null && user.getRepos().contains(repoFullName)) {
                return user;
            }
        }
        return null;
    }

    public int getAllUsersCount() {
        return users.size();
    }

    public List<Map<String, Object>> getGlobalReviewHistory() {
        return new ArrayList<>(globalReviewHistory);
    }
}
