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
package io.micronaut.discovery.consul;

import io.micronaut.discovery.consul.client.v1.AbstractConsulClient;
import io.micronaut.discovery.consul.client.v1.ConsulCatalogEntry;
import io.micronaut.discovery.consul.client.v1.ConsulHealthEntry;
import io.micronaut.discovery.consul.client.v1.ConsulNewServiceEntry;
import io.micronaut.discovery.consul.client.v1.ConsulOperations;
import io.micronaut.discovery.consul.client.v1.ConsulServiceEntry;
import io.micronaut.discovery.consul.client.v1.KeyValue;
import io.micronaut.discovery.consul.client.v1.LocalAgentConfiguration;
import io.micronaut.discovery.consul.client.v1.MemberEntry;
import io.micronaut.http.HttpStatus;
import org.reactivestreams.Publisher;

import java.util.List;
import java.util.Map;

/**
 * A subclass of {@link AbstractConsulClient} written for an earlier version: it only implements the abstract methods
 * of that version, delegating them to another implementation. It is not a bean.
 */
public class LegacyConsulClient extends AbstractConsulClient {

    private final ConsulOperations delegate;

    public LegacyConsulClient(ConsulOperations delegate) {
        this.delegate = delegate;
    }

    @Override
    public Publisher<Boolean> putValue(String key, String value) {
        return delegate.putValue(key, value);
    }

    @Override
    public Publisher<List<KeyValue>> readValues(String key) {
        return delegate.readValues(key);
    }

    @Override
    public Publisher<List<KeyValue>> readValues(String key, String datacenter, Boolean raw, String separator) {
        return delegate.readValues(key, datacenter, raw, separator);
    }

    @Override
    public Publisher<HttpStatus> pass(String checkId, String note) {
        return delegate.pass(checkId, note);
    }

    @Override
    public Publisher<HttpStatus> warn(String checkId, String note) {
        return delegate.warn(checkId, note);
    }

    @Override
    public Publisher<HttpStatus> fail(String checkId, String note) {
        return delegate.fail(checkId, note);
    }

    @Override
    public Publisher<String> status() {
        return delegate.status();
    }

    @Override
    public Publisher<Boolean> register(ConsulCatalogEntry entry) {
        return delegate.register(entry);
    }

    @Override
    public Publisher<Boolean> deregister(ConsulCatalogEntry entry) {
        return delegate.deregister(entry);
    }

    @Override
    public Publisher<HttpStatus> register(ConsulNewServiceEntry entry) {
        return delegate.register(entry);
    }

    @Override
    public Publisher<HttpStatus> deregister(String service) {
        return delegate.deregister(service);
    }

    @Override
    public Publisher<Map<String, ConsulServiceEntry>> findServices() {
        return delegate.findServices();
    }

    @Override
    public Publisher<List<MemberEntry>> getMembers() {
        return delegate.getMembers();
    }

    @Override
    public Publisher<LocalAgentConfiguration> getSelf() {
        return delegate.getSelf();
    }

    @Override
    public Publisher<List<ConsulHealthEntry>> findHealthyServices(String service, Boolean passing, String tag, String dc) {
        return delegate.findHealthyServices(service, passing, tag, dc);
    }

    @Override
    public Publisher<List<ConsulCatalogEntry>> getNodes() {
        return delegate.getNodes();
    }

    @Override
    public Publisher<List<ConsulCatalogEntry>> getNodes(String datacenter) {
        return delegate.getNodes(datacenter);
    }

    @Override
    public Publisher<Map<String, List<String>>> getServiceNames() {
        return delegate.getServiceNames();
    }

    @Override
    public void close() {
        // nothing to release
    }
}
