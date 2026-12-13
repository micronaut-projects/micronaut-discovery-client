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
import org.reactivestreams.Publisher;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;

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
    // the report of the last status sent to Eureka, until a recovery claims it
    private final AtomicReference<Report> currentReport = new AtomicReference<>();
    // the last status reported, which a queued re-registration sends in place of the one it was made for
    private final AtomicReference<HealthStatus> latestStatus = new AtomicReference<>();
    // guards deregistered and the additions to pendingRegistrations, so that a re-registration and a de-registration do not interleave
    private final Object recoveryLock = new Object();
    // guarded by recoveryLock
    private boolean deregistered;
    // complete once the registration sent to Eureka they track completed, failed or was cancelled, one per registration
    // in flight, added while holding recoveryLock
    private final Set<Mono<Void>> pendingRegistrations = ConcurrentHashMap.newKeySet();
    // the status of the re-registration in progress on this thread, applied by register(ServiceInstance)
    private final ThreadLocal<InstanceInfo.Status> reRegistrationStatus = new ThreadLocal<>();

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
            latestStatus.set(status);
            InstanceInfo instanceInfo = registration.getInstanceInfo();
            // record the report before sending it, so that a recovery can tell whether a newer report superseded it. An
            // equal status sends no status update, so the pending report stays current. Selected and published
            // atomically: a report a recovery claimed in the meantime is not restored, as it could be claimed again
            final Report[] replaced = new Report[1];
            final Report report = currentReport.updateAndGet(current -> {
                replaced[0] = current;
                return current != null && current.status().equals(status) ? current : new Report(status);
            });
            final Report previous = replaced[0];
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
                        reRegister(instance, report);
                    }
                }, throwable -> {
                    // compared by code: a status outside the standard ones, such as a 599 from a proxy, has no HttpStatus
                    if (throwable instanceof HttpClientResponseException hcre && hcre.code() == HttpStatus.NOT_FOUND.getCode()) {
                        if (LOG.isWarnEnabled()) {
                            LOG.warn("Instance [{}] no longer registered with Eureka. Attempting re-registration.", instance.getId());
                        }
                        reRegister(instance, report);
                        return;
                    }
                    String errorMessage = getErrorMessage(throwable, "Error reporting passing state to Eureka: ");
                    if (LOG.isErrorEnabled()) {
                        LOG.error(errorMessage, throwable);
                    }
                });
            }

            if (report != previous) {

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
                        reRegister(instance, report);
                    }
                }, throwable -> {
                    // compared by code: a status outside the standard ones, such as a 599 from a proxy, has no HttpStatus
                    if (throwable instanceof HttpClientResponseException hcre && hcre.code() == HttpStatus.NOT_FOUND.getCode()) {
                        if (LOG.isWarnEnabled()) {
                            LOG.warn("Instance [{}] no longer registered with Eureka. Attempting re-registration.", instance.getId());
                        }
                        reRegister(instance, report);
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

    /**
     * Re-registers an instance Eureka lost while it reported the given status. The instance is registered with that
     * status, so an unhealthy instance is not advertised as UP, and the status is reported again with the next
     * heartbeat in case the registration lost it.
     *
     * @param instance The instance
     * @param report   The report Eureka did not acknowledge
     */
    private void reRegister(ServiceInstance instance, Report report) {
        HealthStatus status = report.status();
        synchronized (recoveryLock) {
            // a report answered after the de-registration must not register the instance again
            if (deregistered || !registered.get()) {
                if (LOG.isDebugEnabled()) {
                    LOG.debug("Skipping the re-registration of instance [{}]: it is being de-registered", instance.getId());
                }
                return;
            }
            // only the report of the current status re-registers: a report superseded by a newer status must not register
            // its stale status, and a heartbeat and a status update of the same report must not both re-register
            if (!currentReport.compareAndSet(report, null)) {
                if (LOG.isDebugEnabled()) {
                    LOG.debug("Skipping the re-registration of instance [{}] with status {}: superseded by a newer report", instance.getId(), status);
                }
                return;
            }
            // dispatch through register(ServiceInstance) so that overrides of it also apply to re-registrations
            reRegistrationStatus.set(translateState(status));
            try {
                register(instance);
            } finally {
                reRegistrationStatus.remove();
            }
        }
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
            performDeregistration(EUREKA_SERVICE_NAME, registration, deregisterPublisher, instanceInfo.getApp());
        }
    }

    /**
     * Tracks a registration until it completed, failed or was cancelled, so that a de-registration waits for every
     * registration in flight, including recoveries that overlap and complete in any order. The registration is sent
     * once the registrations in flight before it completed, so that Eureka receives them in the order they were made:
     * an older re-registration reaching Eureka last would otherwise leave it with a stale status.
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
        Mono<Void> previous;
        synchronized (recoveryLock) {
            // in the same critical section, so that a concurrent de-registration either waits for this registration or
            // happens before it was cleared, and a re-registration only gets here once it checked it is not de-registered
            deregistered = false;
            previous = Mono.when(new ArrayList<>(pendingRegistrations));
            pendingRegistrations.add(pending);
        }
        return previous.then(registration).doOnTerminate(release).doOnCancel(release);
    }

    @Override
    protected void register(ServiceInstance instance) {
        EurekaConfiguration.EurekaRegistrationConfiguration registration = eurekaConfiguration.getRegistration();
        if (registration != null) {
            InstanceInfo instanceInfo = registration.getInstanceInfo();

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

            InstanceInfo.Status reRegistration = reRegistrationStatus.get();
            Publisher<HttpStatus> registerPublisher;
            if (reRegistration != null) {
                // a re-registration carries the reported status on a copy, without changing the configured one
                registerPublisher = reRegistration(new InstanceInfo(instanceInfo), reRegistration);
            } else {
                InstanceInfo registeredInfo = instanceInfo;
                // deferred, as it is sent once the registrations in flight before it completed
                registerPublisher = tracked(Mono.defer(() -> Mono.from(eurekaClient.register(registeredInfo.getApp(), registeredInfo))));
            }
            performRegistration(EUREKA_SERVICE_NAME, registration, instance, registerPublisher);
        }
    }

    /**
     * A re-registration, sent with the latest reported status: queued behind another registration, it may be sent
     * after a newer status was reported, which it must not undo.
     *
     * @param instanceInfo The copy of the instance info to send
     * @param status       The status of the report Eureka did not acknowledge, used until a status was reported
     * @return The re-registration
     */
    private Publisher<HttpStatus> reRegistration(InstanceInfo instanceInfo, InstanceInfo.Status status) {
        return tracked(Mono.defer(() -> {
            HealthStatus latest = latestStatus.get();
            InstanceInfo.Status sent = latest != null ? translateState(latest) : status;
            instanceInfo.setStatus(sent);
            Runnable reconcile = () -> {
                HealthStatus current = latestStatus.get();
                if (current != null && translateState(current) != sent) {
                    // a status reported while the re-registration was in flight may have reached Eureka before it, and an
                    // equal status sends no status update: the next heartbeat reports the status again
                    currentReport.set(null);
                }
            };
            // whatever its outcome: Eureka may have applied a re-registration whose response failed, timed out or was
            // cancelled
            return Mono.from(eurekaClient.register(instanceInfo.getApp(), instanceInfo))
                .doOnTerminate(reconcile)
                .doOnCancel(reconcile);
        }));
    }

    /**
     * Subclasses can override to customize the instance info.
     *
     * @param instanceInfo The instance info
     */
    protected void customizeInstanceInfo(InstanceInfo instanceInfo) {
        // no-op
    }

    /**
     * A status sent to Eureka. Its heartbeat and status update share it, as do the following pulses with an equal
     * status, which send no status update of their own, so that a recovery is claimed once per report, and a late
     * answer to a report a recovery already claimed does not register the instance again.
     *
     * @param status The status
     */
    private record Report(HealthStatus status) {

        @Override
        public boolean equals(Object o) {
            // reports are compared by identity: two reports of an equal status are distinct
            return this == o;
        }

        @Override
        public int hashCode() {
            return System.identityHashCode(this);
        }
    }
}
