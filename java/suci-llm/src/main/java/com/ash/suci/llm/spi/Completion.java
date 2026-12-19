// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.llm.spi;

/**
 * A provider's answer.
 *
 * @param text        the answer as received (the gateway checks it against the schema)
 * @param tokensIn    tokens the provider counted for the request
 * @param tokensOut   tokens of the answer
 * @param modelDigest the digest or version the provider says answered (null: as configured)
 * @param refused     the model declined to answer (a safety refusal); recorded as POLICY
 */
public record Completion(String text, int tokensIn, int tokensOut, String modelDigest, boolean refused) {
    public Completion {
        text = text == null ? "" : text;
        if (tokensIn < 0 || tokensOut < 0) {
            throw new IllegalArgumentException("token counts are not negative");
        }
    }

    @Override
    public String toString() {
        return "Completion[tokensIn=" + tokensIn + ", tokensOut=" + tokensOut + ", refused=" + refused + "]";
    }
}
