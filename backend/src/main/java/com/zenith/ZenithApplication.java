package com.zenith;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.scheduling.annotation.EnableScheduling;

import java.time.Clock;
import java.util.TimeZone;

@SpringBootApplication
@EnableScheduling
public class ZenithApplication {

    @Bean
    Clock clock() {
        return Clock.systemUTC();
    }

    public static void main(String[] args) {
        // Crypto days are UTC days everywhere in Zenith.
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
        SpringApplication.run(ZenithApplication.class, args);
    }
}
