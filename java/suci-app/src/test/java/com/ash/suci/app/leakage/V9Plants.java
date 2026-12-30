// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.leakage;

import com.ash.suci.app.search.EmbedderRegistry;
import com.ash.suci.embed.Embedder;
import com.ash.suci.persistence.PgVectors;
import java.util.List;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;

/**
 * What leakage v9 plants in the server, test-only and off unless a probe turns it on: the planted leak of S15 §7 ("the policy check switched
 * off in the test"). {@code EmbedPolicy.allows} is final and rule 1 cannot be overridden, so the plant switches the check off the only way a
 * bug could: while {@link #leak} is on, the node's embedders tell the policy check that the hosted embedder is {@code local}, and keep sending
 * to the hosted endpoint. A sealed Edition is then queued, opened and sent; the embedding family's probe must catch its text in the fake's
 * record. Import {@link Beans} with {@code @Import}. The flag is static: the v9 classes run one at a time.
 */
public final class V9Plants {

    /** While on, every embedder for passages says it is local and does not leave the host, whatever it is. */
    public static volatile boolean leak;

    private V9Plants() {
    }

    @TestConfiguration
    public static class Beans {

        /** The node's own registry ({@code EmbedConfiguration.embedderRegistry}) behind the plant; closed by its own bean, not here. */
        @Bean(destroyMethod = "")
        @Primary
        EmbedderRegistry v9PlantedEmbedders(@Qualifier("embedderRegistry") EmbedderRegistry real) {
            return new Planted(real);
        }
    }

    /** The node's registry, unchanged unless {@link #leak} is on. */
    static final class Planted implements EmbedderRegistry {
        private final EmbedderRegistry real;

        Planted(EmbedderRegistry real) {
            this.real = real;
        }

        @Override
        public Embedder forModel(PgVectors.Model model) {
            Embedder e = real.forModel(model);
            return leak ? local(e) : e;
        }

        @Override
        public Embedder forQueries(PgVectors.Model model) {
            return real.forQueries(model);
        }

        @Override
        public boolean on() {
            return real.on();
        }

        @Override
        public void check(PgVectors.Model model) {
            real.check(model);
        }

        @Override
        public String endpointHost(PgVectors.Model model) {
            return real.endpointHost(model);
        }

        @Override
        public void close() {
            // the real registry is closed by its own bean
        }
    }

    /** {@code e}, sending where it sends, but telling whoever asks that it is local: the policy check is blind to it. */
    static Embedder local(Embedder e) {
        return new Embedder() {
            @Override
            public Answer embed(List<Text> texts, Kind kind, Pin pin) {
                return e.embed(texts, kind, pin);
            }

            @Override
            public Info info() {
                Info i = e.info();
                return new Info(i.path(), "local", i.maxBatch(), false);
            }

            @Override
            public boolean usable() {
                return e.usable();
            }

            @Override
            public void close() {
                // the real embedder is closed by its registry
            }
        };
    }
}
