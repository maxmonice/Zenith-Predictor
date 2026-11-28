package com.zenith;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

import java.util.TimeZone;

@SpringBootApplication
public class ZenithApplication {

    public static void main(String[] args) {
        // Crypto days are UTC days everywhere in Zenith.
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
        SpringApplication.run(ZenithApplication.class, args);
    }
}
