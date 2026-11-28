package com.zenith.api;

import com.zenith.security.AppUser;
import com.zenith.security.AppUserRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.net.CookieManager;
import java.net.HttpCookie;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

/**
 * The exact SPA sequence over real HTTP (MockMvc's security helpers hide CSRF cookie behaviour).
 * No database: JPA/Flyway are excluded and the user repository is mocked.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
    "spring.autoconfigure.exclude="
        + "org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration,"
        + "org.springframework.boot.autoconfigure.orm.jpa.HibernateJpaAutoConfiguration,"
        + "org.springframework.boot.autoconfigure.flyway.FlywayAutoConfiguration,"
        + "org.springframework.boot.autoconfigure.data.jpa.JpaRepositoriesAutoConfiguration",
    "zenith.admin.username=admin",
    "zenith.admin.password=correct-horse-battery"
})
class BrowserAuthFlowTest {

    @LocalServerPort int port;
    @Autowired PasswordEncoder encoder;
    @MockitoBean AppUserRepository users;

    private final CookieManager cookies = new CookieManager();
    private final HttpClient http = HttpClient.newBuilder().cookieHandler(cookies).build();

    @Test
    void csrfThenLoginThenMeThenLogout() throws Exception {
        when(users.findByUsername(anyString())).thenReturn(Optional.empty());
        when(users.findByUsername("admin"))
            .thenReturn(Optional.of(new AppUser("admin", encoder.encode("correct-horse-battery"))));

        assertThat(get("/api/me").statusCode()).isEqualTo(401);

        assertThat(get("/api/auth/csrf").statusCode()).isEqualTo(200);
        assertThat(xsrf()).as("XSRF-TOKEN cookie").isNotNull();

        assertThat(postForm("/api/auth/login", "username=admin&password=wrong").statusCode()).isEqualTo(401);
        assertThat(postForm("/api/auth/login", "username=admin&password=correct-horse-battery").statusCode()).isEqualTo(204);

        var me = get("/api/me");
        assertThat(me.statusCode()).isEqualTo(200);
        assertThat(me.body()).contains("\"username\":\"admin\"");

        // Login rotates the CSRF token; the SPA re-fetches it when the cookie is gone.
        if (xsrf() == null) get("/api/auth/csrf");
        assertThat(postForm("/api/auth/logout", "").statusCode()).isEqualTo(204);
        assertThat(get("/api/me").statusCode()).isEqualTo(401);
    }

    @Test
    void postWithoutCsrfHeaderIsForbidden() throws Exception {
        get("/api/auth/csrf");
        var req = HttpRequest.newBuilder(uri("/api/auth/login"))
            .header("Content-Type", "application/x-www-form-urlencoded")
            .POST(HttpRequest.BodyPublishers.ofString("username=admin&password=x")).build();
        assertThat(http.send(req, HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(403);
    }

    private HttpResponse<String> get(String path) throws Exception {
        return http.send(HttpRequest.newBuilder(uri(path)).GET().build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> postForm(String path, String body) throws Exception {
        var req = HttpRequest.newBuilder(uri(path))
            .header("Content-Type", "application/x-www-form-urlencoded")
            .header("X-XSRF-TOKEN", xsrf())
            .POST(HttpRequest.BodyPublishers.ofString(body)).build();
        return http.send(req, HttpResponse.BodyHandlers.ofString());
    }

    private String xsrf() {
        return cookies.getCookieStore().getCookies().stream()
            .filter(c -> c.getName().equals("XSRF-TOKEN") && !c.getValue().isEmpty())
            .map(HttpCookie::getValue).findFirst().orElse(null);
    }

    private URI uri(String path) { return URI.create("http://localhost:" + port + path); }
}
