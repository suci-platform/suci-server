// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
/**
 * Sūci's bundled language model (Sprint 13, §6 of the contract; design in Bundled_LLM.md): {@code BundledProvider}, the provider kind
 * {@code bundled}, owns llama.cpp's {@code llama-server} as a child process on {@code 127.0.0.1} with a random key, and hands the wire work to
 * {@code OpenAiCompatibleProvider}. Its residency is {@code local}, fixed in code. It reaches the server through
 * {@link com.ash.suci.llm.spi.LlmProviderFactory} and reports through {@link com.ash.suci.llm.spi.LlmStatus}.
 *
 * <p>The model's pieces are joined as the embedder's are ({@code ModelFile}); the runtime package is checked file by file ({@code RuntimePackage});
 * the child's life is {@code Child}'s. Design: suchi-docs {@code design/Bundled_LLM.md}; build of the runtimes: {@code tools/llama-runtime/}.
 */
package com.ash.suci.llm.bundled;
