// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.librarian;

import com.ash.suci.app.SuciApplication;
import java.io.IOException;
import java.util.Map;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.context.TypeExcludeFilter;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.type.classreading.MetadataReader;
import org.springframework.core.type.classreading.MetadataReaderFactory;

/**
 * The real server for the S14 bench: in the bench's own JVM, or, through {@link #main}, in a JVM of its own that the kill-and-retry run can
 * kill mid-call.
 */
public final class LibrarianBenchServer {

    private LibrarianBenchServer() {
    }

    /** Test classes are not scanned: their test configurations would replace the server's own beans (as SearchBenchServer does). */
    static final class NoTestBeans extends TypeExcludeFilter {
        @Override
        public boolean match(MetadataReader reader, MetadataReaderFactory factory) throws IOException {
            return reader.getResource().getURI().toString().contains("/test-classes/");
        }

        @Override
        public boolean equals(Object o) {
            return o instanceof NoTestBeans;
        }

        @Override
        public int hashCode() {
            return NoTestBeans.class.hashCode();
        }
    }

    /** Settings as command-line arguments, which come before application.yaml. */
    static String[] args(Map<String, String> settings) {
        return settings.entrySet().stream().map(e -> "--" + e.getKey() + "=" + e.getValue()).toArray(String[]::new);
    }

    static ConfigurableApplicationContext start(String[] args) {
        return new SpringApplicationBuilder(SuciApplication.class)
                .initializers(ctx -> ctx.getBeanFactory().registerSingleton("s14BenchNoTestBeans", new NoTestBeans()))
                .run(args);
    }

    public static void main(String[] args) {
        start(args);
    }
}
