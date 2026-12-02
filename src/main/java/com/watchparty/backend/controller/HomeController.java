package com.watchparty.backend.controller;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * What someone sees who opens the backend's address in a browser: a short note that this is the
 * API and that it is running, instead of an unexplained 401. Public, and says nothing else.
 */
@RestController
public class HomeController {

    @GetMapping("/")
    public Map<String, String> home() {
        return Map.of(
                "service", "Watch Party backend",
                "status", "running",
                "health", "/actuator/health"
        );
    }
}
