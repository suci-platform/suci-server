// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.llm.spi;

import com.ash.suci.llm.LlmSettings;

/**
 * Makes the providers of one kind (Sprint 13). The server builds {@code openai} and {@code stub} itself; another kind, such as
 * {@code bundled} (module {@code suci-llm-bundled}), comes from a factory bean of that kind. A configured provider whose kind has no factory
 * stops the server with one sentence, so a setting is never silently ignored.
 */
public interface LlmProviderFactory {

    /** The {@code llm.provider.<name>.kind} it makes. */
    String kind();

    /** The provider for one configured entry; may start nothing yet (a provider may start its model on first use). */
    LlmProvider create(LlmSettings.Provider config, LlmSettings settings);
}
