package com.videorec.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

/** Minimal JSON-over-HTTP helper for the API integration tests (no extra test dependency). */
final class HttpJson {

    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private final ObjectMapper mapper = new ObjectMapper();
    private final String baseUrl;

    HttpJson(int port) {
        this.baseUrl = "http://127.0.0.1:" + port;
    }

    Resp get(String path) {
        return send(HttpRequest.newBuilder(URI.create(baseUrl + path))
                .timeout(Duration.ofSeconds(15)).GET().build());
    }

    Resp post(String path, String json) {
        return send(HttpRequest.newBuilder(URI.create(baseUrl + path))
                .timeout(Duration.ofSeconds(15))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json))
                .build());
    }

    /** POST without a body or Content-Type, used to exercise missing-body validation. */
    Resp postWithoutBody(String path) {
        return send(HttpRequest.newBuilder(URI.create(baseUrl + path))
                .timeout(Duration.ofSeconds(15))
                .POST(HttpRequest.BodyPublishers.noBody())
                .build());
    }

    private Resp send(HttpRequest request) {
        try {
            HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
            String body = response.body();
            JsonNode json = null;
            if (body != null && !body.isBlank()) {
                try {
                    json = mapper.readTree(body);
                } catch (Exception ignored) {
                    // Non-JSON bodies (e.g. Tomcat's HTML 400) are kept as text for messages.
                    json = null;
                }
            }
            return new Resp(response.statusCode(), body, response.headers(), json);
        } catch (IOException e) {
            throw new IllegalStateException("HTTP call failed: " + request.uri(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("HTTP call interrupted: " + request.uri(), e);
        }
    }

    record Resp(int status, String body, HttpHeaders headers, JsonNode json) {
        String header(String name) {
            return headers.firstValue(name).orElse("");
        }

        String code() {
            return json != null && json.hasNonNull("code") ? json.get("code").asText() : null;
        }
    }
}
