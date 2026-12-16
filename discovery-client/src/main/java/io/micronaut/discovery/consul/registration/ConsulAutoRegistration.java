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
package io.micronaut.discovery.consul.registration;

import io.micronaut.context.annotation.Requires;
import io.micronaut.context.env.Environment;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;
import io.micronaut.core.convert.value.ConvertibleValues;
import io.micronaut.core.util.StringUtils;
import io.micronaut.discovery.EmbeddedServerInstance;
import io.micronaut.discovery.ServiceInstance;
import io.micronaut.discovery.ServiceInstanceIdGenerator;
import io.micronaut.discovery.client.registration.DiscoveryServiceAutoRegistration;
import io.micronaut.discovery.consul.ConsulConfiguration;
import io.micronaut.discovery.consul.client.v1.ConsulCheck;
import io.micronaut.discovery.consul.client.v1.ConsulCheckStatus;
import io.micronaut.discovery.consul.client.v1.ConsulClient;
import io.micronaut.discovery.consul.client.v1.ConsulNewServiceEntry;
import io.micronaut.discovery.exceptions.DiscoveryException;
import io.micronaut.discovery.registration.RegistrationException;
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

import java.net.InetAddress;
import java.net.MalformedURLException;
import java.net.URL;
import java.net.UnknownHostException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Auto registration implementation for consul.
 *
 * @author Graeme Rocher
 * @since 1.0
 */
@Singleton
@Requires(beans = {ConsulClient.class, ConsulConfiguration.class})
public class ConsulAutoRegistration extends DiscoveryServiceAutoRegistration {
    private static final String DEFAULT_CHECK_STATUS = ConsulCheckStatus.PASSING.toString();
    private final ConsulClient consulClient;
    private final HeartbeatConfiguration heartbeatConfiguration;
    private final ConsulConfiguration consulConfiguration;
    private final ServiceInstanceIdGenerator idGenerator;
    private final Environment environment;
    // the initial status of the check of the re-registration in progress on this thread, see reRegister
    private final ThreadLocal<String> recoveryCheckStatus = new ThreadLocal<>();
    // guards deregistered, so that a re-registration and a de-registration do not interleave
    private final Object recoveryLock = new Object();
    // guarded by recoveryLock
    private boolean deregistered;
    // complete once the registration sent to Consul they track completed, failed or was cancelled, one per registration
    // in flight, added while holding recoveryLock
    private final Set<Mono<Void>> pendingRegistrations = ConcurrentHashMap.newKeySet();

    /**
     * @param environment            The environment
     * @param consulClient           The Consul client
     * @param heartbeatConfiguration The heartbeat configuration
     * @param consulConfiguration    The Consul configuration
     * @param idGenerator            The id generator
     */
    protected ConsulAutoRegistration(
        Environment environment,
        ConsulClient consulClient,
        HeartbeatConfiguration heartbeatConfiguration,
        ConsulConfiguration consulConfiguration,
        ServiceInstanceIdGenerator idGenerator) {

        super(consulConfiguration.getRegistration());
        this.environment = environment;
        this.consulClient = consulClient;
        this.heartbeatConfiguration = heartbeatConfiguration;
        this.consulConfiguration = consulConfiguration;
        this.idGenerator = idGenerator;
    }

    @Override
    protected void pulsate(ServiceInstance instance, HealthStatus status) {
        ConsulConfiguration.ConsulRegistrationConfiguration registration = consulConfiguration.getRegistration();
        if (registration != null && !registration.getCheck().isHttp() && registration.getCheck().isEnabled() && registered.get()) {

            String serviceId = idGenerator.generateId(environment, instance);
            String checkId = defaultCheckId(registration.getCheck(), serviceId);
            if (LOG.isDebugEnabled()) {
                LOG.debug("Reporting status for Check ID [{}]: {}", checkId, status);
            }

            boolean passing = status.equals(HealthStatus.UP);
            String state = passing ? "passing" : "failure";
            // a check recreated by re-registration starts in the state this heartbeat reports
            String checkStatus = passing ? DEFAULT_CHECK_STATUS : ConsulCheckStatus.CRITICAL.toString();
            // send a request to /agent/check/pass/:check_id or /agent/check/fail/:check_id
            Publisher<HttpStatus> reportPublisher = passing
                ? consulClient.pass(checkId)
                : consulClient.fail(checkId, status.getDescription().orElse(null));
            Mono.from(reportPublisher).hasElement().subscribe(reported -> {
                if (Boolean.TRUE.equals(reported)) {
                    if (LOG.isDebugEnabled()) {
                        LOG.debug("Successfully reported {} state to Consul", state);
                    }
                } else {
                    // the Micronaut Reactor HTTP client turns the 404 response for an unknown check into an empty result
                    if (LOG.isWarnEnabled()) {
                        LOG.warn("Consul did not acknowledge the {} state of check [{}]. Attempting re-registration of instance [{}].", state, checkId, instance.getId());
                    }
                    reRegister(instance, checkStatus);
                }
            }, throwable -> onReportError(instance, serviceId, checkId, state, checkStatus, throwable));
        }
    }

    private void onReportError(ServiceInstance instance, String serviceId, String checkId, String state, String checkStatus, Throwable throwable) {
        if (isUnknownCheck(throwable)) {
            if (LOG.isWarnEnabled()) {
                LOG.warn("Check [{}] is unknown to Consul. Attempting re-registration of instance [{}].", checkId, instance.getId());
            }
            reRegister(instance, checkStatus);
            return;
        }

        if (LOG.isErrorEnabled()) {
            LOG.error(getErrorMessage(throwable, "Error reporting " + state + " state to Consul: "), throwable);
        }

        // check if the service is still registered with the Consul agent
        Mono.from(consulClient.findServices()).subscribe(services -> {
            if (!services.containsKey(serviceId)) {
                if (LOG.isInfoEnabled()) {
                    LOG.info("Instance [{}] no longer registered with Consul. Attempting re-registration.", instance.getId());
                }
                reRegister(instance, checkStatus);
            }
        }, lookupError -> {
            if (LOG.isDebugEnabled()) {
                LOG.debug("Unable to verify the registration of instance [{}] with Consul: {}", instance.getId(), lookupError.getMessage(), lookupError);
            }
        });
    }

    /**
     * Whether Consul rejected a TTL check update because it does not know the check. Recent Consul
     * versions respond with a 404, older ones with a 500 that names the check.
     *
     * @param throwable The error
     * @return True if the check is unknown to Consul
     */
    private static boolean isUnknownCheck(Throwable throwable) {
        Throwable current = throwable;
        for (int depth = 0; current != null && depth < 10; depth++) {
            if (current instanceof HttpClientResponseException e) {
                // compared by code: a status outside the standard ones, such as a 599 from a proxy, has no HttpStatus
                int code = e.code();
                if (code == HttpStatus.NOT_FOUND.getCode()) {
                    return true;
                }
                if (code == HttpStatus.INTERNAL_SERVER_ERROR.getCode()) {
                    String body = e.getResponse().getBody(String.class).orElse(null);
                    return isUnknownCheckMessage(body) || isUnknownCheckMessage(e.getMessage());
                }
                return false;
            }
            current = current.getCause();
        }
        return false;
    }

    private static boolean isUnknownCheckMessage(@Nullable String message) {
        if (message == null) {
            return false;
        }
        String lowerCase = message.toLowerCase(Locale.ENGLISH);
        return lowerCase.contains("unknown check") || lowerCase.contains("does not have associated ttl");
    }

    @Override
    protected void deregister(ServiceInstance instance) {
        ConsulConfiguration.ConsulRegistrationConfiguration registration = consulConfiguration.getRegistration();
        if (registration != null) {
            String applicationName = instance.getId();
            String serviceId = idGenerator.generateId(environment, instance);
            Mono<Void> pendingRegistration;
            synchronized (recoveryLock) {
                // a recovery triggered by a heartbeat sent before the shutdown must not register the instance again
                deregistered = true;
                pendingRegistration = Mono.when(new ArrayList<>(pendingRegistrations));
            }
            // a registration still in flight, such as a recovery Consul has not answered yet or is retried, would
            // recreate the service once it is de-registered, so it is awaited first
            Publisher<HttpStatus> deregisterPublisher = pendingRegistration.then(Mono.defer(() -> Mono.from(consulClient.deregister(serviceId))));
            final String discoveryService = "Consul";
            performDeregistration(discoveryService, registration, deregisterPublisher, applicationName);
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
        String checkStatus = recoveryCheckStatus.get();
        register(instance, checkStatus != null ? checkStatus : DEFAULT_CHECK_STATUS);
    }

    /**
     * Registers an instance again after Consul lost it or its check. The registration dispatches through
     * {@link #register(ServiceInstance)}, so overrides of it also apply, and is skipped once the instance is being
     * de-registered.
     *
     * @param instance    The instance
     * @param checkStatus The initial status of the recreated check
     */
    private void reRegister(ServiceInstance instance, String checkStatus) {
        synchronized (recoveryLock) {
            if (deregistered || !registered.get()) {
                if (LOG.isDebugEnabled()) {
                    LOG.debug("Skipping the re-registration of instance [{}]: it is being de-registered", instance.getId());
                }
                return;
            }
            recoveryCheckStatus.set(checkStatus);
            try {
                register(instance);
            } finally {
                recoveryCheckStatus.remove();
            }
        }
    }

    /**
     * The ID of the default check: the configured ID or the ID Consul assigns to the only check of a service.
     *
     * @param checkConfig The check configuration
     * @param serviceId   The service ID
     * @return The check ID
     */
    @NonNull
    private static String defaultCheckId(ConsulConfiguration.ConsulRegistrationConfiguration.@NonNull CheckConfiguration checkConfig,
                                         @NonNull String serviceId) {
        return checkConfig.getId().orElse("service:" + serviceId);
    }

    /**
     * Registers the instance with its check in the given initial status.
     *
     * @param instance    The instance
     * @param checkStatus The initial status of the check
     */
    private void register(ServiceInstance instance, String checkStatus) {
        ConsulConfiguration.ConsulRegistrationConfiguration registration = consulConfiguration.getRegistration();
        if (registration != null) {
            String applicationName = instance.getId();
            validateApplicationName(applicationName);
            if (StringUtils.isNotEmpty(applicationName)) {
                String address = address(instance, registration);
                Map<String, String> meta = new HashMap<>(registration.getMeta());
                String serviceId = idGenerator.generateId(environment, instance);
                ConsulNewServiceEntry serviceEntry = new ConsulNewServiceEntry(
                    applicationName,
                    address,
                    instance.getPort(),
                    tags(instance, registration),
                    serviceId,
                    meta,
                    createChecks(instance, registration, address, checkStatus));
                Publisher<HttpStatus> registerFlowable = tracked(Mono.from(consulClient.register(serviceEntry)));
                performRegistration("Consul", registration, instance, registerFlowable);
            }
        }
    }

    @NonNull
    private List<String> tags(@NonNull ServiceInstance instance,
                              ConsulConfiguration.@NonNull ConsulRegistrationConfiguration registration) {
        List<String> tags = new ArrayList<>(registration.getTags());
        if (instance instanceof EmbeddedServerInstance embeddedServerInstance) {
            ApplicationConfiguration applicationConfiguration = embeddedServerInstance.getEmbeddedServer().getApplicationConfiguration();
            ApplicationConfiguration.InstanceConfiguration instanceConfiguration = applicationConfiguration.getInstance();
            instanceConfiguration.getGroup().ifPresent(g -> {
                    validateName(g, "Instance Group");
                    tags.add(ServiceInstance.GROUP + "=" + g);
                }

            );
            instanceConfiguration.getZone().ifPresent(z -> {
                    validateName(z, "Instance Zone");
                    tags.add(ServiceInstance.ZONE + "=" + z);
                }
            );

            // include metadata as tags
            ConvertibleValues<String> metadata = embeddedServerInstance.getMetadata();
            for (Map.Entry<String, String> entry : metadata) {
                tags.add(entry.getKey() + "=" + entry.getValue());
            }
        }
        return tags;
    }

    @NonNull
    private List<ConsulCheck> createChecks(@NonNull ServiceInstance instance,
                                           ConsulConfiguration.@NonNull ConsulRegistrationConfiguration registration,
                                           String address,
                                           String checkStatus) {
        ConsulConfiguration.ConsulRegistrationConfiguration.CheckConfiguration checkConfig = registration.getCheck();
        if (checkConfig.isEnabled()) {
            return Collections.singletonList(createCheck(checkConfig, instance, registration, address, checkStatus));
        }
        return Collections.emptyList();
    }

    private String address(@NonNull ServiceInstance instance,
                           ConsulConfiguration.@NonNull ConsulRegistrationConfiguration registration) {
        String address = null;
        if (registration.isPreferIpAddress()) {
            address = registration.getIpAddr().orElseGet(() -> {
                final String host = instance.getHost();
                try {
                    final InetAddress inetAddress = InetAddress.getByName(host);
                    return inetAddress.getHostAddress();
                } catch (UnknownHostException e) {
                    throw new RegistrationException("Failed to lookup IP address for host [" + host + "]: " + e.getMessage(), e);
                }
            });
        }
        if (StringUtils.isEmpty(address)) {
            address = instance.getHost();
        }
        return address;
    }

    private ConsulCheck createCheck(ConsulConfiguration.ConsulRegistrationConfiguration.@NonNull CheckConfiguration checkConfig,
                                    @NonNull ServiceInstance instance,
                                    ConsulConfiguration.@NonNull ConsulRegistrationConfiguration registration,
                                    @Nullable String address,
                                    String checkStatus) {

        ConsulCheck check = new ConsulCheck();
        check.setDeregisterCriticalServiceAfter(deregisterCriticalServiceAfterCheck(checkConfig));
        checkConfig.getId().ifPresent(check::setId);
        check.setStatus(checkStatus);
        checkConfig.getNotes().ifPresent(check::setNotes);
        if (heartbeatConfiguration.isEnabled() && !checkConfig.isHttp()) {
            check.setTtl(heartbeatConfiguration.getInterval().plus(Duration.ofSeconds(10)).toSeconds() + "s");
        } else {
            check.setInterval(checkInternal(checkConfig));
            httpCheckUrl(instance, registration, address).ifPresent(check::setHttp);
            check.setMethod(checkConfig.getMethod());
            checkConfig.getTlsSkipVerify().ifPresent(check::setTlsSkipVerify);
            check.setHeader(checkConfig.getHeaders());
        }
        return check;
    }

    @Nullable
    private String deregisterCriticalServiceAfterCheck(ConsulConfiguration.ConsulRegistrationConfiguration.@NonNull CheckConfiguration checkConfig) {
        return checkConfig.getDeregisterCriticalServiceAfter().map(d -> d.toMinutes() + "m").orElse(null);
    }

    @Nullable
    private String checkInternal(ConsulConfiguration.ConsulRegistrationConfiguration.@NonNull CheckConfiguration checkConfig) {
        return checkConfig.getInterval().toSeconds() + "s";
    }

    private Optional<URL> httpCheckUrl(@NonNull ServiceInstance instance,
                                       ConsulConfiguration.@NonNull ConsulRegistrationConfiguration registration,
                                       @Nullable String address) {
        if (instance instanceof EmbeddedServerInstance embeddedServerInstance) {
            EmbeddedServer embeddedServer = embeddedServerInstance.getEmbeddedServer();
            URL serverURL = embeddedServer.getURL();
            if (registration.isPreferIpAddress() && address != null) {
                try {
                    serverURL = new URL(embeddedServer.getURL().getProtocol(), address, embeddedServer.getPort(), embeddedServer.getURL().getPath());
                } catch (MalformedURLException e) {
                    if (LOG.isErrorEnabled()) {
                        LOG.error("invalid url for health check: {}:{}/{}", embeddedServer.getURL().getProtocol() + address, embeddedServer.getPort(), embeddedServer.getURL().getPath());
                    }
                    throw new DiscoveryException("Invalid health path configured: " + registration.getHealthPath());
                }
            }
            try {
                return Optional.of(new URL(serverURL, registration.getHealthPath().orElse("/health")));
            } catch (MalformedURLException e) {
                throw new DiscoveryException("Invalid health path configured: " + registration.getHealthPath());
            }
        }
        return Optional.empty();
    }
}
