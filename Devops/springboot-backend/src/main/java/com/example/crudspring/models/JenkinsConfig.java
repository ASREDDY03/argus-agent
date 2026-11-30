package com.example.crudspring.models;

import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

@Entity
@Table(name = "jenkins_config")
public class JenkinsConfig {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    private String url;
    private String job;
    private String user;
    private String token;
    private String slackWebhookUrl;
    private String appBaseUrl;        // public URL of the Argus UI — used for Slack deep-links
    private Long slaDurationSeconds; // max acceptable build duration; null = disabled

    public JenkinsConfig() {}

    public Long getId() { return id; }
    public String getUrl() { return url; }
    public String getJob() { return job; }
    public String getUser() { return user; }
    public String getToken() { return token; }
    public String getSlackWebhookUrl() { return slackWebhookUrl; }
    public String getAppBaseUrl() { return appBaseUrl; }

    public void setUrl(String url) { this.url = url; }
    public void setJob(String job) { this.job = job; }
    public void setUser(String user) { this.user = user; }
    public void setToken(String token) { this.token = token; }
    public void setSlackWebhookUrl(String slackWebhookUrl) { this.slackWebhookUrl = slackWebhookUrl; }
    public void setAppBaseUrl(String appBaseUrl) { this.appBaseUrl = appBaseUrl; }
    public Long getSlaDurationSeconds() { return slaDurationSeconds; }
    public void setSlaDurationSeconds(Long slaDurationSeconds) { this.slaDurationSeconds = slaDurationSeconds; }
}
