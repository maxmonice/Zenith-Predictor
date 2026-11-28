package com.zenith.security;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;

/** Creates the single admin account from env vars on first start. Never overwrites an existing user. */
@Component
class AdminBootstrap implements ApplicationRunner {

    static final int MIN_PASSWORD_LENGTH = 12;
    private static final Logger log = LoggerFactory.getLogger(AdminBootstrap.class);

    private final AppUserRepository users;
    private final PasswordEncoder encoder;
    private final String username;
    private final String password;

    AdminBootstrap(AppUserRepository users, PasswordEncoder encoder,
                   @Value("${zenith.admin.username}") String username,
                   @Value("${zenith.admin.password}") String password) {
        this.users = users;
        this.encoder = encoder;
        this.username = username;
        this.password = password;
    }

    @Override
    public void run(ApplicationArguments args) {
        if (users.count() > 0) return;
        if (username.isBlank() || password.length() < MIN_PASSWORD_LENGTH) {
            throw new IllegalStateException("No user exists yet: set ZENITH_ADMIN_USERNAME and ZENITH_ADMIN_PASSWORD ("
                + MIN_PASSWORD_LENGTH + "+ characters) in .env, then restart.");
        }
        users.save(new AppUser(username.trim(), encoder.encode(password)));
        log.info("Created admin user '{}'", username.trim());
    }
}
