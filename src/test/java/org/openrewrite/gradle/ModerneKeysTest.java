/*
 * Copyright 2026 the original author or authors.
 * <p>
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 * <p>
 * https://www.apache.org/licenses/LICENSE-2.0
 * <p>
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.openrewrite.gradle;

import org.junit.jupiter.api.Test;

import java.security.interfaces.ECPublicKey;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The keys built into the plugin are exactly Moderne's: a rotation changes this test with the resource.
 */
class ModerneKeysTest {
    /**
     * AWS KMS alias/codegenome-recipe-laws-1: the SHA-256 of its DER SubjectPublicKeyInfo, the keyid of its envelopes.
     */
    static final String RECIPE_LAWS_1 = "54a3ba15689bfb9f7225157854df660e81a61e2fdbf2decfc7a912d386b96756";

    @Test
    void theBuiltInKeysAreModernesRecipeLawKeys() {
        List<ReleaseSignatures.TrustedKey> keys = ModerneKeys.pems().stream().map(ReleaseSignatures.TrustedKey::parse).toList();

        assertThat(keys).extracting(ReleaseSignatures.TrustedKey::id).containsExactly(RECIPE_LAWS_1);
        for (ReleaseSignatures.TrustedKey key : keys) {
            assertThat(key.publicKey()).isInstanceOf(ECPublicKey.class);
            assertThat(((ECPublicKey) key.publicKey()).getParams().getCurve().getField().getFieldSize()).isEqualTo(256);
        }
    }
}
