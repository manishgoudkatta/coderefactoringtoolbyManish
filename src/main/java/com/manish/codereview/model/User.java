package com.manish.codereview.model;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

public class User {
    private String login;
    private String name;
    private String avatarUrl;
    private String accessToken;
    private List<String> repos = new ArrayList<>();
    private List<Map<String, Object>> reviews = new ArrayList<>();
    private String createdAt;
    private String lastLogin;

    // Constructors
    public User() {}

    public User(String login, String name, String avatarUrl, String accessToken, String createdAt, String lastLogin) {
        this.login = login;
        this.name = name;
        this.avatarUrl = avatarUrl;
        this.accessToken = accessToken;
        this.createdAt = createdAt;
        this.lastLogin = lastLogin;
    }

    // Getters and Setters
    public String getLogin() { return login; }
    public void setLogin(String login) { this.login = login; }

    public String getName() { return name; }
    public void setName(String name) { this.name = name; }

    public String getAvatarUrl() { return avatarUrl; }
    public void setAvatarUrl(String avatarUrl) { this.avatarUrl = avatarUrl; }

    public String getAccessToken() { return accessToken; }
    public void setAccessToken(String accessToken) { this.accessToken = accessToken; }

    public List<String> getRepos() { return repos; }
    public void setRepos(List<String> repos) { this.repos = repos; }

    public List<Map<String, Object>> getReviews() { return reviews; }
    public void setReviews(List<Map<String, Object>> reviews) { this.reviews = reviews; }

    public String getCreatedAt() { return createdAt; }
    public void setCreatedAt(String createdAt) { this.createdAt = createdAt; }

    public String getLastLogin() { return lastLogin; }
    public void setLastLogin(String lastLogin) { this.lastLogin = lastLogin; }
}
