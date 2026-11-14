package com.sparxilium.gitstatus.webhook;

import java.io.IOException;
import java.io.InputStream;
import java.util.Collections;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

import org.springframework.context.annotation.Profile;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

import com.sparxilium.gitstatus.GitStatusApplication;
import com.sparxilium.gitstatus.config.AppSettings;
import com.sparxilium.gitstatus.db.ConfigStore;

import jakarta.servlet.http.HttpServletRequest;

/**
 * Public HTTP surface: webhook receivers and a health check. There is intentionally no
 * endpoint that reads or changes configuration (SEC-008).
 */
@RestController
@Profile(GitStatusApplication.PROFILE_DAEMON)
public class WebhookController {

    private final WebhookService service;
    private final AppSettings settings;
    private final ConfigStore store;
    private final ClientIpResolver clientIp;

    public WebhookController(WebhookService service, AppSettings settings, ConfigStore store, ClientIpResolver clientIp) {
        this.service = service;
        this.settings = settings;
        this.store = store;
        this.clientIp = clientIp;
    }

    @PostMapping("/webhooks/{provider}")
    public ResponseEntity<String> receive(@PathVariable String provider, HttpServletRequest request) throws IOException {
        String providerId = provider.toLowerCase(Locale.ROOT);
        String ip = clientIp.resolve(request.getRemoteAddr(), request.getHeader(clientIp.headerName()));
        WebhookService.Result rejected = service.checkSource(providerId, ip);
        if (rejected != null) {
            return reply(rejected);
        }
        long declared = request.getContentLengthLong();
        if (declared > settings.webhookMaxBodyBytes()) {
            return ResponseEntity.status(413).body("payload too large");
        }
        byte[] body;
        try (InputStream in = request.getInputStream()) {
            body = in.readNBytes(settings.webhookMaxBodyBytes() + 1);
        }
        if (body.length > settings.webhookMaxBodyBytes()) {
            return ResponseEntity.status(413).body("payload too large");
        }
        Map<String, String> headers = new HashMap<>();
        for (String name : Collections.list(request.getHeaderNames())) {
            headers.put(name.toLowerCase(Locale.ROOT), request.getHeader(name));
        }
        return reply(service.handle(providerId, headers, body, ip));
    }

    private static ResponseEntity<String> reply(WebhookService.Result result) {
        return ResponseEntity.status(result.status()).contentType(MediaType.TEXT_PLAIN).body(result.body());
    }

    @GetMapping(value = "/health", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<String> health() {
        try {
            store.revision();
            return ResponseEntity.ok("{\"status\":\"UP\"}");
        } catch (RuntimeException e) {
            return ResponseEntity.status(503).body("{\"status\":\"DOWN\"}");
        }
    }
}
