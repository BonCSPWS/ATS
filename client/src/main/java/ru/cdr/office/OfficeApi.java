package ru.cdr.office;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLException;
import javax.net.ssl.TrustManagerFactory;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;

final class OfficeApi {
    private static final long RESPONSE_LIMIT = 8 * 1024 * 1024;
    private final HttpClient http;
    private final URI endpoint;
    private final String token;

    OfficeApi(String address, Path trustFile) {
        try {
            endpoint = URI.create(address.strip());
        } catch (IllegalArgumentException ex) {
            throw new Failure(0, "Проверьте адрес конторы.");
        }
        if (!"https".equalsIgnoreCase(endpoint.getScheme()) || endpoint.getHost() == null
                || endpoint.getUserInfo() != null || endpoint.getQuery() != null || endpoint.getFragment() != null
                || !(endpoint.getPath().isEmpty() || endpoint.getPath().equals("/"))
                || endpoint.getPort() > 65535 || endpoint.getPort() == 0) {
            throw new Failure(0, "Укажите адрес вида https://office.example.org:8765");
        }
        token = null;
        var builder = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(6))
                .followRedirects(HttpClient.Redirect.NEVER);
        if (Files.exists(trustFile)) {
            builder.sslContext(trust(trustFile));
        }
        http = builder.build();
    }

    private OfficeApi(URI endpoint, HttpClient http, String token) {
        this.endpoint = endpoint;
        this.http = http;
        this.token = token;
    }

    OfficeApi withSession(String token) {
        if (!token.matches("[A-Za-z0-9_-]{43}")) {
            throw new Failure(0, "Контора вернула недействительный сеанс.");
        }
        return new OfficeApi(endpoint, http, token);
    }

    private static SSLContext trust(Path trustFile) {
        try (var stream = Files.newInputStream(trustFile)) {
            var store = KeyStore.getInstance(KeyStore.getDefaultType());
            store.load(null);
            int index = 0;
            for (Certificate cert : CertificateFactory.getInstance("X.509").generateCertificates(stream)) {
                store.setCertificateEntry("office-" + index++, cert);
            }
            if (index == 0) {
                throw new IOException("empty certificate file");
            }
            var managers = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            managers.init(store);
            var context = SSLContext.getInstance("TLS");
            context.init(null, managers.getTrustManagers(), null);
            return context;
        } catch (Exception ex) {
            throw new Failure(0, "Не удалось прочитать сертификат cdr-office-ca.pem.");
        }
    }

    CompletableFuture<JsonObject> get(String path) {
        return request(path, null, null).thenApply(Snapshot::data);
    }

    CompletableFuture<JsonObject> post(String path, JsonObject data) {
        return request(path, data, null).thenApply(Snapshot::data);
    }

    CompletableFuture<Snapshot> snapshot(String path, String etag) {
        return request(path, null, etag);
    }

    private CompletableFuture<Snapshot> request(String path, JsonObject data, String etag) {
        var request = HttpRequest.newBuilder(endpoint.resolve("/v1/" + path))
                .timeout(Duration.ofSeconds(12))
                .header("Accept", "application/json");
        if (token != null) {
            request.header("Authorization", "Bearer " + token);
        }
        if (etag != null) {
            request.header("If-None-Match", etag);
        }
        if (data != null) {
            request.header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(data.toString()));
        }
        var handler = HttpResponse.BodyHandlers.limiting(HttpResponse.BodyHandlers.ofByteArray(), RESPONSE_LIMIT);
        return http.sendAsync(request.build(), handler).orTimeout(15, TimeUnit.SECONDS).thenApply(response -> {
            int code = response.statusCode();
            if (code == 304 && etag != null) {
                return new Snapshot(null, etag);
            }
            JsonObject json;
            try {
                json = JsonParser.parseString(new String(response.body(), java.nio.charset.StandardCharsets.UTF_8))
                        .getAsJsonObject();
            } catch (RuntimeException ex) {
                throw new Failure(code, "Получен неверный ответ конторы.");
            }
            if (code != 200) {
                throw new Failure(code, text(json, "error", "Операция отклонена конторой."));
            }
            return new Snapshot(json, response.headers().firstValue("ETag").orElse(null));
        });
    }

    record Snapshot(JsonObject data, String etag) {}

    static String text(JsonObject object, String key, String fallback) {
        var value = object.get(key);
        return value == null || value.isJsonNull() ? fallback : value.getAsString();
    }

    static Throwable cause(Throwable error) {
        return error instanceof CompletionException && error.getCause() != null ? error.getCause() : error;
    }

    static String message(Throwable error) {
        return switch (cause(error)) {
            case Failure failure -> failure.getMessage();
            case SSLException ignored -> "Не удалось проверить сертификат HTTPS конторы.";
            default -> "Нет связи с конторой. Проверьте адрес и подключение.";
        };
    }

    static final class Failure extends RuntimeException {
        final int status;

        Failure(int status, String message) {
            super(message);
            this.status = status;
        }
    }
}
