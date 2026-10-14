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
import io.micronaut.context.exceptions.ConfigurationException;
import io.micronaut.core.order.OrderUtil;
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
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import org.reactivestreams.Publisher;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import reactor.core.scheduler.Schedulers;

import java.net.InetAddress;
import java.net.MalformedURLException;
import java.net.URL;
import java.net.UnknownHostException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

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
    private static final String SERVICE_CHECK_PREFIX = "service:";
    private static final Pattern ABSOLUTE_URL = Pattern.compile("[A-Za-z][A-Za-z0-9+.-]*://");
    private final ConsulClient consulClient;
    private final HeartbeatConfiguration heartbeatConfiguration;
    private final ConsulConfiguration consulConfiguration;
    private final ServiceInstanceIdGenerator idGenerator;
    private final Environment environment;
    private final List<ConsulCheckConfiguration> checkConfigurations;
    private final List<ConsulCheckCustomizer> checkCustomizers;
    // the initial status of the check of the re-registration in progress on this thread, see reRegister
    private final ThreadLocal<String> recoveryCheckStatus = new ThreadLocal<>();
    // guards deregistered, so that a re-registration and a de-registration do not interleave
    private final Object recoveryLock = new Object();
    // guarded by recoveryLock
    private boolean deregistered;
    // complete once the registration sent to Consul they track completed, failed or was cancelled, one per registration
    // in flight, added while holding recoveryLock
    private final Set<Mono<Void>> pendingRegistrations = ConcurrentHashMap.newKeySet();
    // the checks registered for each service ID, and those to deregister
    private final Map<String, ServiceChecks> serviceChecks = new ConcurrentHashMap<>();
    private @Nullable ConsulCheckDeregistrationClient checkDeregistrationClient;

    /**
     * @param environment            The environment
     * @param consulClient           The Consul client
     * @param heartbeatConfiguration The heartbeat configuration
     * @param consulConfiguration    The Consul configuration
     * @param idGenerator            The id generator
     * @deprecated Use {@link #ConsulAutoRegistration(Environment, ConsulClient, HeartbeatConfiguration, ConsulConfiguration, ServiceInstanceIdGenerator, List, List)} instead
     */
    @Deprecated(since = "5.3.0")
    protected ConsulAutoRegistration(
        Environment environment,
        ConsulClient consulClient,
        HeartbeatConfiguration heartbeatConfiguration,
        ConsulConfiguration consulConfiguration,
        ServiceInstanceIdGenerator idGenerator) {
        this(environment, consulClient, heartbeatConfiguration, consulConfiguration, idGenerator, List.of(), List.of());
    }

    /**
     * @param environment            The environment
     * @param consulClient           The Consul client
     * @param heartbeatConfiguration The heartbeat configuration
     * @param consulConfiguration    The Consul configuration
     * @param idGenerator            The id generator
     * @param checkConfigurations    The additional checks configured under {@value ConsulCheckConfiguration#PREFIX}
     * @param checkCustomizers       The customizers of the registered checks
     * @since 5.3.0
     */
    @Inject
    protected ConsulAutoRegistration(
        Environment environment,
        ConsulClient consulClient,
        HeartbeatConfiguration heartbeatConfiguration,
        ConsulConfiguration consulConfiguration,
        ServiceInstanceIdGenerator idGenerator,
        List<ConsulCheckConfiguration> checkConfigurations,
        List<ConsulCheckCustomizer> checkCustomizers) {

        super(consulConfiguration.getRegistration());
        this.environment = environment;
        this.consulClient = consulClient;
        this.heartbeatConfiguration = heartbeatConfiguration;
        this.consulConfiguration = consulConfiguration;
        this.idGenerator = idGenerator;
        List<ConsulCheckConfiguration> checks = new ArrayList<>(checkConfigurations);
        checks.sort(Comparator.comparing(ConsulCheckConfiguration::getName));
        this.checkConfigurations = List.copyOf(checks);
        List<ConsulCheckCustomizer> customizers = new ArrayList<>(checkCustomizers);
        OrderUtil.sort(customizers);
        this.checkCustomizers = List.copyOf(customizers);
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
            serviceChecks.remove(serviceId);
            // a registration still in flight, such as a recovery Consul has not answered yet or is retried, would
            // recreate the service once it is de-registered, so it is awaited first
            Publisher<HttpStatus> deregisterPublisher = pendingRegistration.then(Mono.defer(() -> Mono.from(consulClient.deregister(serviceId))));
            final String discoveryService = "Consul";
            // a failed fail-fast registration stops the server on the event loop, which must not block,
            // so the de-registration is then sent without waiting for it
            boolean block = registration.isFailFast() && !Schedulers.isInNonBlockingThread();
            performDeregistration(discoveryService, registration, deregisterPublisher, applicationName, block);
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
        return checkConfig.getId().orElse(SERVICE_CHECK_PREFIX + serviceId);
    }

    /**
     * Sets the client that removes the checks a registration of a service no longer includes.
     *
     * @param checkDeregistrationClient The client
     * @since 5.3.0
     */
    @Inject
    void setCheckDeregistrationClient(@Nullable ConsulCheckDeregistrationClient checkDeregistrationClient) {
        this.checkDeregistrationClient = checkDeregistrationClient;
    }

    /**
     * Consul keeps the checks of a previous registration of a service with the same ID that the new registration
     * does not define, so once the service is registered the checks this application registered for it before and
     * no longer defines are deregistered.
     * <p>
     * The registrations of a service, each followed by its deregistrations, run one after the other, so that a
     * deregistration does not remove a check a later registration defines again. The checks are known as registered
     * once Consul acknowledges the registration, and a check stays to deregister until Consul acknowledges its
     * deregistration, so that a failed request is attempted again with the next registration.
     *
     * @param serviceId The service ID
     * @param checks    The checks of the registration
     * @param register  The registration
     * @return The tracked registration followed by the deregistration of the dropped checks
     */
    private Publisher<HttpStatus> deregisterDroppedChecks(String serviceId, List<ConsulCheck> checks, Publisher<HttpStatus> register) {
        Set<String> checkIds = new HashSet<>();
        for (ConsulCheck check : checks) {
            checkIds.add(check.getId());
        }
        ServiceChecks state = serviceChecks.computeIfAbsent(serviceId, id -> new ServiceChecks());
        Mono<HttpStatus> registration = Mono.defer(() -> Mono.from(register))
            .flatMap(status -> deregisterDropped(serviceId, state, checkIds).thenReturn(status));
        Sinks.Empty<Void> done = Sinks.empty();
        Mono<Void> previous = state.replaceLast(done.asMono());
        // starts once the previous registration of the service and its deregistrations completed, failed or were
        // cancelled. Released before the outcome is delivered: a failed fail-fast registration stops the server, whose
        // de-registration waits for the registrations queued after it. It is no longer pending before the next one
        // starts, which may fail at once and de-register on this thread, waiting for the pending registrations: a
        // completion reaches the release of tracked before the hook after it, and a cancellation, for example by the
        // registration timeout, reaches the release before the hook inside it
        return tracked(previous.then(registration).doOnCancel(done::tryEmitEmpty))
            .doOnTerminate(done::tryEmitEmpty);
    }

    private Mono<Void> deregisterDropped(String serviceId, ServiceChecks state, Set<String> checkIds) {
        List<String> dropped = state.registered(checkIds);
        ConsulCheckDeregistrationClient client = checkDeregistrationClient;
        if (client == null || dropped.isEmpty()) {
            return Mono.empty();
        }
        return Flux.fromIterable(dropped)
            .concatMap(checkId -> Mono.from(client.deregisterCheck(checkId))
                .then(Mono.fromRunnable(() -> deregistered(serviceId, state, checkId)))
                .onErrorResume(e -> {
                    if (e instanceof HttpClientResponseException hcre && hcre.code() == HttpStatus.NOT_FOUND.getCode()) {
                        // already removed
                        deregistered(serviceId, state, checkId);
                    } else {
                        LOG.warn("Unable to deregister check [{}] that service [{}] no longer defines, it is deregistered with the next registration: {}",
                            checkId, serviceId, e.getMessage());
                    }
                    return Mono.empty();
                }))
            .then();
    }

    private static void deregistered(String serviceId, ServiceChecks state, String checkId) {
        state.deregistered(checkId);
        LOG.debug("Deregistered check [{}] that service [{}] no longer defines", checkId, serviceId);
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
                if (instance instanceof EmbeddedServerInstance embeddedServerInstance) {
                    // the zone tag predates the service metadata, which is where Spring Cloud Consul looks for it; a zone
                    // configured in the registration metadata wins, as discovery clients read it from there before.
                    // A zone in the instance metadata is tagged after the instance zone, so it is the zone of the tags
                    embeddedServerInstance.getMetadata().get(ServiceInstance.ZONE, String.class)
                        .or(() -> embeddedServerInstance.getEmbeddedServer().getApplicationConfiguration().getInstance().getZone())
                        .ifPresent(zone -> meta.putIfAbsent(ServiceInstance.ZONE, zone));
                }
                String serviceId = idGenerator.generateId(environment, instance);
                List<ConsulCheck> checks = createChecks(instance, registration, address, serviceId, checkStatus);
                ConsulNewServiceEntry serviceEntry = new ConsulNewServiceEntry(
                    applicationName,
                    address,
                    instance.getPort(),
                    tags(instance, registration),
                    serviceId,
                    meta,
                    checks);
                Publisher<HttpStatus> registerFlowable = deregisterDroppedChecks(serviceId, checks, consulClient.register(serviceEntry));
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
                                           @NonNull String serviceId,
                                           String checkStatus) {
        List<ConsulCheck> checks = new ArrayList<>(checkConfigurations.size() + 1);
        ConsulConfiguration.ConsulRegistrationConfiguration.CheckConfiguration checkConfig = registration.getCheck();
        if (checkConfig.isEnabled()) {
            ConsulCheck check = createCheck(checkConfig, instance, registration, address, checkStatus);
            // Consul derives the ID of a check without an explicit ID from its position once a service has more
            // than one check, so set it explicitly to keep the ID the TTL heartbeat reports to stable
            check.setId(defaultCheckId(checkConfig, serviceId));
            checks.add(check);
        }
        for (ConsulCheckConfiguration additionalCheck : checkConfigurations) {
            if (additionalCheck.isEnabled()) {
                checks.add(createAdditionalCheck(additionalCheck, instance, registration, address, serviceId));
            }
        }
        for (ConsulCheckCustomizer customizer : checkCustomizers) {
            customizer.customize(instance, serviceId, checks);
        }
        assignMissingCheckIds(checks, serviceId);
        return checks;
    }

    /**
     * A check a customizer adds without an ID gets one, an empty ID included, so that it is deregistered once it is no longer defined: Consul
     * would assign one this application does not know. The ID is derived from the name of the check, or else from its
     * position, as Consul does.
     */
    private static void assignMissingCheckIds(List<ConsulCheck> checks, String serviceId) {
        Set<String> ids = new HashSet<>();
        for (ConsulCheck check : checks) {
            if (StringUtils.isNotEmpty(check.getId())) {
                ids.add(check.getId());
            }
        }
        for (int i = 0; i < checks.size(); i++) {
            ConsulCheck check = checks.get(i);
            if (StringUtils.isEmpty(check.getId())) {
                String base = SERVICE_CHECK_PREFIX + serviceId + ':' + (StringUtils.isNotEmpty(check.getName()) ? check.getName() : String.valueOf(i + 1));
                String id = base;
                for (int n = 2; !ids.add(id); n++) {
                    id = base + '-' + n;
                }
                check.setId(id);
            }
        }
    }

    @NonNull
    private ConsulCheck createAdditionalCheck(@NonNull ConsulCheckConfiguration checkConfig,
                                              @NonNull ServiceInstance instance,
                                              ConsulConfiguration.@NonNull ConsulRegistrationConfiguration registration,
                                              @Nullable String address,
                                              @NonNull String serviceId) {
        String name = checkConfig.getName();
        int types = (checkConfig.getHttp().isPresent() ? 1 : 0)
            + (checkConfig.getTcp().isPresent() ? 1 : 0)
            + (checkConfig.getGrpc().isPresent() ? 1 : 0)
            + (checkConfig.getTtl().isPresent() ? 1 : 0);
        if (types != 1) {
            throw new ConfigurationException("Consul check [" + name + "] must define exactly one of http, tcp, grpc or ttl, see "
                + ConsulCheckConfiguration.PREFIX + "." + name);
        }

        ConsulCheck check = new ConsulCheck();
        check.setName(name);
        check.setId(checkConfig.getId().orElse(SERVICE_CHECK_PREFIX + serviceId + ":" + name));
        checkConfig.getNotes().ifPresent(check::setNotes);
        checkConfig.getStatus().ifPresent(status -> check.setStatus(status.toString()));
        checkConfig.getDeregisterCriticalServiceAfter().map(ConsulAutoRegistration::goDuration).ifPresent(check::setDeregisterCriticalServiceAfter);
        Optional<Duration> ttl = checkConfig.getTtl();
        if (ttl.isPresent()) {
            check.setTtl(goDuration(ttl.get()));
            return check;
        }

        check.setInterval(goDuration(checkConfig.getInterval()));
        checkConfig.getTimeout().map(ConsulAutoRegistration::goDuration).ifPresent(check::setTimeout);
        checkConfig.getTlsSkipVerify().ifPresent(check::setTlsSkipVerify);
        checkConfig.getHttp().ifPresent(http -> {
            check.setHttp(additionalCheckUrl(name, http, instance, registration, address));
            checkConfig.getMethod().ifPresent(check::setMethod);
            if (!checkConfig.getHeaders().isEmpty()) {
                check.setHeader(new HashMap<>(checkConfig.getHeaders()));
            }
        });
        checkConfig.getTcp().ifPresent(check::setTcp);
        checkConfig.getGrpc().ifPresent(grpc -> {
            check.setGrpc(grpc);
            checkConfig.getGrpcUseTls().ifPresent(check::setGrpcUseTls);
        });
        return check;
    }

    @NonNull
    private URL additionalCheckUrl(@NonNull String name,
                                   @NonNull String http,
                                   @NonNull ServiceInstance instance,
                                   ConsulConfiguration.@NonNull ConsulRegistrationConfiguration registration,
                                   @Nullable String address) {
        try {
            // only a scheme at the start makes the URL absolute: a relative URL may contain :// in its query
            if (ABSOLUTE_URL.matcher(http).lookingAt()) {
                return new URL(http);
            }
            URL serverUrl = serverUrl(instance, registration, address).orElseGet(() -> {
                try {
                    return instance.getURI().toURL();
                } catch (MalformedURLException | IllegalArgumentException e) {
                    throw new ConfigurationException("Unable to resolve the URL of Consul check [" + name + "]: " + e.getMessage(), e);
                }
            });
            return new URL(serverUrl, http);
        } catch (MalformedURLException e) {
            throw new ConfigurationException("Invalid URL [" + http + "] configured for Consul check [" + name + "]", e);
        }
    }

    /**
     * Formats a duration in the format Consul expects, for example {@code 10s}, {@code 1500ms} or {@code 500us},
     * keeping its full precision.
     *
     * @param duration The duration
     * @return The formatted duration
     */
    @NonNull
    static String goDuration(@NonNull Duration duration) {
        int nanos = duration.getNano();
        if (nanos == 0) {
            return duration.getSeconds() + "s";
        }
        if (nanos % 1_000_000 == 0) {
            return duration.toMillis() + "ms";
        }
        long totalNanos = duration.toNanos();
        return totalNanos % 1_000 == 0 ? (totalNanos / 1_000) + "us" : totalNanos + "ns";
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
        return serverUrl(instance, registration, address).map(serverURL -> {
            try {
                return new URL(serverURL, registration.getHealthPath().orElse("/health"));
            } catch (MalformedURLException _) {
                throw new DiscoveryException("Invalid health path configured: " + registration.getHealthPath());
            }
        });
    }

    private Optional<URL> serverUrl(@NonNull ServiceInstance instance,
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
            return Optional.of(serverURL);
        }
        return Optional.empty();
    }

    /**
     * The checks of a service.
     */
    private static final class ServiceChecks {
        // the checks of the last registration Consul acknowledged
        private Set<String> registered = Set.of();
        // the checks to deregister
        private final Set<String> dropped = new HashSet<>();
        // completes once the last registration and its deregistrations completed
        private Mono<Void> last = Mono.empty();

        /**
         * @param next Completes once the next registration and its deregistrations completed
         * @return Completes once the previous registration and its deregistrations completed
         */
        synchronized Mono<Void> replaceLast(Mono<Void> next) {
            Mono<Void> previous = last;
            last = next;
            return previous;
        }

        /**
         * Records the checks of a registration Consul acknowledged.
         *
         * @param checkIds The IDs of the checks of the registration
         * @return The IDs of the checks to deregister, sorted
         */
        synchronized List<String> registered(Set<String> checkIds) {
            for (String registeredId : registered) {
                if (!checkIds.contains(registeredId)) {
                    dropped.add(registeredId);
                }
            }
            // a check defined again is kept
            dropped.removeAll(checkIds);
            registered = Set.copyOf(checkIds);
            return dropped.stream().sorted().toList();
        }

        /**
         * @param checkId The ID of a check Consul deregistered
         */
        synchronized void deregistered(String checkId) {
            dropped.remove(checkId);
        }
    }
}
