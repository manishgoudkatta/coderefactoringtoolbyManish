package com.manish.codereview;

import io.github.cdimascio.dotenv.Dotenv;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableAsync;

import java.io.File;

@SpringBootApplication
@EnableAsync
public class CodeReviewApplication {

    public static void main(String[] args) {
        // Look for .env file
        File dotenvFile = findDotenvFile();
        if (dotenvFile != null) {
            System.out.println("⚡ Loading environment variables from: " + dotenvFile.getAbsolutePath());
            try {
                Dotenv dotenv = Dotenv.configure()
                        .directory(dotenvFile.getAbsoluteFile().getParent())
                        .filename(dotenvFile.getName())
                        .ignoreIfMalformed()
                        .ignoreIfMissing()
                        .load();

                dotenv.entries().forEach(entry -> {
                    // Set as system property if not already set in environment
                    if (System.getProperty(entry.getKey()) == null && System.getenv(entry.getKey()) == null) {
                        System.setProperty(entry.getKey(), entry.getValue());
                    }
                });
            } catch (Exception e) {
                System.err.println("⚠️ Warning: Failed to load .env: " + e.getMessage());
            }
        } else {
            System.out.println("ℹ️ No .env file found. Relying on system environment variables.");
        }

        SpringApplication.run(CodeReviewApplication.class, args);
    }

    private static File findDotenvFile() {
        // Try current dir
        File f = new File(".env");
        if (f.exists()) return f;

        // Try parent dir
        f = new File("../.env");
        if (f.exists()) return f;

        // Try sibling backend dir (where the Python .env lives)
        f = new File("../backend/.env");
        if (f.exists()) return f;

        f = new File("backend/.env");
        if (f.exists()) return f;

        f = new File("../ai-pr-guardian/backend/.env");
        if (f.exists()) return f;

        return null;
    }
}
