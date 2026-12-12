/*
 * Copyright 2017-2026 original authors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.micronaut.discovery.consul.watch;

import io.micronaut.core.annotation.Internal;

/**
 * Signals that a watched KV path does not exist in Consul although Consul answered the query, e.g. with
 * other keys sharing the path as prefix.
 *
 * @since 5.3.0
 */
@Internal
final class KvNotFoundException extends RuntimeException {

    KvNotFoundException(final String kvPath) {
        super("No KV found with kvPath=" + kvPath, null, false, false);
    }
}
