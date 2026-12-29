// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.models;

import com.ash.suci.embed.Embedder;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** Puts the model gate in front of whatever embedder the node builds, so no caller can reach it around the gate. */
@Configuration
public class ModelsConfiguration {

    @Bean
    static BeanPostProcessor gatedEmbedders(ObjectProvider<ModelGate> gate) {
        return new BeanPostProcessor() {
            @Override
            public Object postProcessAfterInitialization(Object bean, String name) {
                return bean instanceof Embedder e && !(bean instanceof GatedEmbedder) ? new GatedEmbedder(e, gate::getObject) : bean;
            }
        };
    }
}
