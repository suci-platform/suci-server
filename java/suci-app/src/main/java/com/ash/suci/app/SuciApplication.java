// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * The Sūci backend, as Drishti's: one Spring Boot application that does the work (access, the Directory, keys, sessions, the shell model);
 * the console (suci-ui) only draws what this server decides. Start: {@code java -Dsuci.config=/etc/suci/suci.yaml -jar suci-app.jar}.
 */
@SpringBootApplication
@EnableScheduling
public class SuciApplication {

    public static void main(String[] args) {
        SpringApplication.run(SuciApplication.class, args);
    }
}
