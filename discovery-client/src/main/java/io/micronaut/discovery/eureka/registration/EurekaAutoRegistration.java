/*
 * Copyright 2017-2020 original authors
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
package io.micronaut.discovery.eureka.registration;

import io.micronaut.context.annotation.Requires;
import io.micronaut.context.env.Environment;
import io.micronaut.core.convert.value.ConvertibleValues;
import io.micronaut.discovery.EmbeddedServerInstance;
import io.micronaut.discovery.ServiceInstance;
import io.micronaut.discovery.ServiceInstanceIdGenerator;
import io.micronaut.discovery.client.registration.DiscoveryServiceAutoRegistration;
import io.micronaut.discovery.eureka.EurekaConfiguration;
import io.micronaut.discovery.eureka.client.v2.EurekaClient;
import io.micronaut.discovery.eureka.client.v2.InstanceInfo;
import io.micronaut.health.HealthStatus;
import io.micronaut.health.HeartbeatConfiguration;
import io.micronaut.http.HttpStatus;
import io.micronaut.http.client.exceptions.HttpClientResponseException;
import io.micronaut.runtime.ApplicationConfiguration;
import io.micronaut.runtime.server.EmbeddedServer;
import jakarta.inject.Singleton;
import org.jspecify.annotations.Nullable;
import org.reactivestreams.Publisher;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import reactor.core.scheduler.Schedulers;

import java.util.ArrayList;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;

/**
 * A {@link io.micronaut.discovery.registration.AutoRegistration} that registers with Eureka.
 *
 * @author Graeme Rocher
 * @since 1.0
 */
@Singleton
@Requires(beans = {EurekaClient.class, EmbeddedServer.class})
@Requires(property = ApplicationConfiguration.APPLICATION_NAME)
public class EurekaAutoRegistration extends DiscoveryServiceAutoRegistration {

    private static final String EUREKA_SERVICE_NAME = "Eureka";
    private final Environment environment;
    private final EurekaClient eurekaClient;
    private final EurekaConfiguration eurekaConfiguration;
    private final HeartbeatConfiguration heartbeatConfiguration;
    private final ServiceInstanceIdGenerator idGenerator;
    private final AtomicReference<HealthStatus> lastStatus = new AtomicReference<>();
    // guards deregistered and the additions to pendingRegistrations, so that a re-registration and a de-registration do not interleave
    private final Object recoveryLock = new Object();
    // guarded by recoveryLock
    private boolean deregistered;
    // complete once the registration sent to Eureka they track completed, failed or was cancelled, one per registration
    // in flight, added while holding recoveryLock
    private final Set<Mono<Void>> pendingRegistrations = ConcurrentHashMap.newKeySet();

    /**
     * @param environment            The environment
     * @param eurekaClient           The Eureka client
     * @param eurekaConfiguration    The Eureka configuration
     * @param heartbeatConfiguration The Heartbeat configuration
     * @param idGenerator            The id generator
     */
    protected EurekaAutoRegistration(
        Environment environment,
        EurekaClient eurekaClient,
        EurekaConfiguration eurekaConfiguration,
        HeartbeatConfiguration heartbeatConfiguration,
        ServiceInstanceIdGenerator idGenerator) {

        super(eurekaConfiguration.getRegistration());
        this.environment = environment;
        this.eurekaClient = eurekaClient;
        this.eurekaConfiguration = eurekaConfiguration;
        this.heartbeatConfiguration = heartbeatConfiguration;
        this.idGenerator = idGenerator;
    }

    @Override
    protected void pulsate(ServiceInstance instance, HealthStatus status) {
        EurekaConfiguration.EurekaRegistrationConfiguration registration = eurekaConfiguration.getRegistration();
        if (heartbeatConfiguration.isEnabled() && registration != null && registered.get()) {
            InstanceInfo instanceInfo = registration.getInstanceInfo();
            if (status.equals(HealthStatus.UP)) {
                Mono<HttpStatus> heartbeatPublisher = Mono.from(eurekaClient.heartbeat(instanceInfo.getApp(), instanceInfo.getId()));
                heartbeatPublisher.hasElement().subscribe(reported -> {
                    if (Boolean.TRUE.equals(reported)) {
                        if (LOG.isDebugEnabled()) {
                            LOG.debug("Successfully reported passing state to Eureka");
                        }
                    } else {
                        // the Micronaut Reactor HTTP client turns the 404 response for an unknown instance into an empty result
                        if (LOG.isWarnEnabled()) {
                            LOG.warn("Eureka did not acknowledge the heartbeat of instance [{}]. Attempting re-registration.", instance.getId());
                        }
                        reRegister(instance, InstanceInfo.Status.UP);
                    }
                }, throwable -> {
                    if (throwable instanceof HttpClientResponseException hcre) {
                        HttpStatus httpStatus = hcre.getStatus();
                        if (httpStatus == HttpStatus.NOT_FOUND) {
                            if (LOG.isWarnEnabled()) {
                                LOG.warn("Instance [{}] no longer registered with Eureka. Attempting re-registration.", instance.getId());
                            }
                            reRegister(instance, InstanceInfo.Status.UP);
                            return;
                        }
                    }
                    String errorMessage = getErrorMessage(throwable, "Error reporting passing state to Eureka: ");
                    if (LOG.isErrorEnabled()) {
                        LOG.error(errorMessage, throwable);
                    }
                });
            }

            final HealthStatus lastStatus = this.lastStatus.getAndSet(status);
            if (lastStatus == null || !lastStatus.equals(status)) {

                InstanceInfo.Status s = translateState(status);
                Mono<HttpStatus> statusPublisher = Mono.from(eurekaClient.updateStatus(instanceInfo.getApp(), instanceInfo.getId(), s));
                statusPublisher.hasElement().subscribe(reported -> {
                    if (Boolean.TRUE.equals(reported)) {
                        if (LOG.isDebugEnabled()) {
                            LOG.debug("Successfully reported status {} to Eureka", s);
                        }
                    } else {
                        // the Micronaut Reactor HTTP client turns the 404 response for an unknown instance into an empty result
                        if (LOG.isWarnEnabled()) {
                            LOG.warn("Eureka did not acknowledge the status {} of instance [{}]. Attempting re-registration.", s, instance.getId());
                        }
                        reRegisterForStatus(instance, status);
                    }
                }, throwable -> {
                    if (throwable instanceof HttpClientResponseException hcre && hcre.getStatus() == HttpStatus.NOT_FOUND) {
                        if (LOG.isWarnEnabled()) {
                            LOG.warn("Instance [{}] no longer registered with Eureka. Attempting re-registration.", instance.getId());
                        }
                        reRegisterForStatus(instance, status);
                        return;
                    }
                    String errorMessage = getErrorMessage(throwable, "Error reporting state to Eureka: ");
                    if (LOG.isErrorEnabled()) {
                        LOG.error(errorMessage, throwable);
                    }
                });
            }

        }
    }

    private void reRegisterForStatus(ServiceInstance instance, HealthStatus status) {
        // register with the status being reported so an unhealthy instance is not advertised as UP,
        // and report the status again with the next heartbeat in case the registration lost it
        this.lastStatus.compareAndSet(status, null);
        reRegister(instance, translateState(status));
    }

    /**
     * Translate a {@link HealthStatus} to a Eureka {@link io.micronaut.discovery.eureka.client.v2.InstanceInfo.Status}.
     *
     * @param status The status
     * @return The {@link io.micronaut.discovery.eureka.client.v2.InstanceInfo.Status} instance
     */
    protected InstanceInfo.Status translateState(HealthStatus status) {
        if (status.equals(HealthStatus.UP)) {
            return InstanceInfo.Status.UP;
        }
        return InstanceInfo.Status.DOWN;
    }

    @Override
    protected void deregister(ServiceInstance instance) {
        EurekaConfiguration.EurekaRegistrationConfiguration registration = eurekaConfiguration.getRegistration();
        if (registration != null) {
            InstanceInfo instanceInfo = registration.getInstanceInfo();

            Mono<Void> pendingRegistration;
            synchronized (recoveryLock) {
                // a heartbeat answered after the shutdown must not register the instance again
                deregistered = true;
                pendingRegistration = Mono.when(new ArrayList<>(pendingRegistrations));
            }
            // a registration still in flight would recreate the instance once it is de-registered, so it is awaited first
            Publisher<HttpStatus> deregisterPublisher = pendingRegistration.then(Mono.defer(() ->
                Mono.from(eurekaClient.deregister(instanceInfo.getApp(), instanceInfo.getId()))));
            // a failed fail-fast registration stops the server on the event loop, which must not block,
            // so the de-registration is then sent without waiting for it
            boolean block = registration.isFailFast() && !Schedulers.isInNonBlockingThread();
            performDeregistration(EUREKA_SERVICE_NAME, registration, deregisterPublisher, instanceInfo.getApp(), block);
        }
    }

    /**
     * Tracks a registration until it completed, failed or was cancelled, so that a de-registration waits for every
     * registration in flight, including recoveries that overlap and complete in any order.
     *
     * @param registration The registration
     * @param <T>          The type of the outcome
     * @return The registration, released before its outcome is delivered: a failed fail-fast registration stops the
     * server, which de-registers
     */
    private <T> Mono<T> tracked(Mono<T> registration) {
        Sinks.Empty<Void> completed = Sinks.empty();
        Mono<Void> pending = completed.asMono();
        // without the lock: a fail-fast de-registration may wait for this registration while it holds the lock
        Runnable release = () -> {
            pendingRegistrations.remove(pending);
            completed.tryEmitEmpty();
        };
        synchronized (recoveryLock) {
            // in the same critical section, so that a concurrent de-registration either waits for this registration or
            // happens before it was cleared, and a re-registration only gets here once it checked it is not de-registered
            deregistered = false;
            pendingRegistrations.add(pending);
        }
        return registration.doOnTerminate(release).doOnCancel(release);
    }

    @Override
    protected void register(ServiceInstance instance) {
        register(instance, null);
    }

    /**
     * Registers the instance, with the given status when it is re-registered after Eureka lost it.
     *
     * @param instance The instance
     * @param status   The status to register the instance with, or {@code null} to keep the configured one
     */
    private void register(ServiceInstance instance, InstanceInfo.@Nullable Status status) {
        EurekaConfiguration.EurekaRegistrationConfiguration registration = eurekaConfiguration.getRegistration();
        if (registration != null) {
            InstanceInfo instanceInfo = registration.getInstanceInfo();
            if (status != null) {
                instanceInfo.setStatus(status);
            }

            if (!registration.isExplicitInstanceId()) {
                instanceInfo.setInstanceId(idGenerator.generateId(environment, instance));
            }

            ConvertibleValues<String> instanceMetadata = instance.getMetadata();
            Properties properties = instanceMetadata.asProperties();
            Map<String, String> targetMetadata = instanceInfo.getMetadata();
            for (Map.Entry<Object, Object> entry : properties.entrySet()) {
                targetMetadata.put(entry.getKey().toString(), entry.getValue().toString());
            }
            if (instance instanceof EmbeddedServerInstance embeddedServerInstance) {
                // the zone metadata is where other instances, and Spring Cloud Netflix, look for the zone; a zone
                // configured in the registration metadata wins, as discovery clients read it from there before
                embeddedServerInstance.getEmbeddedServer().getApplicationConfiguration().getInstance().getZone()
                    .ifPresent(zone -> targetMetadata.putIfAbsent(ServiceInstance.ZONE, zone));
            }
            customizeInstanceInfo(instanceInfo);
            validateApplicationName(instanceInfo.getApp());

            Publisher<HttpStatus> registerPublisher = tracked(Mono.from(eurekaClient.register(instanceInfo.getApp(), instanceInfo)));
            performRegistration(EUREKA_SERVICE_NAME, registration, instance, registerPublisher);
        }
    }

    /**
     * Registers the instance again after Eureka lost it, unless it is being de-registered.
     *
     * @param instance The instance
     * @param status   The status to register the instance with
     */
    private void reRegister(ServiceInstance instance, InstanceInfo.Status status) {
        synchronized (recoveryLock) {
            if (deregistered || !registered.get()) {
                if (LOG.isDebugEnabled()) {
                    LOG.debug("Skipping the re-registration of instance [{}]: it is being de-registered", instance.getId());
                }
                return;
            }
            register(instance, status);
        }
    }

    /**
     * Subclasses can override to customize the instance info.
     *
     * @param instanceInfo The instance info
     */
    protected void customizeInstanceInfo(InstanceInfo instanceInfo) {
        // no-op
    }
}
