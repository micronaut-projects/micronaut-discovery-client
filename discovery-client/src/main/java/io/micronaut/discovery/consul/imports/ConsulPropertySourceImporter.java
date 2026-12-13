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
package io.micronaut.discovery.consul.imports;

import io.micronaut.context.env.AbstractPropertySourceLoader;
import io.micronaut.context.env.DefaultPropertyPlaceholderResolver;
import io.micronaut.context.env.PropertyPlaceholderResolver;
import io.micronaut.context.env.PropertySource;
import io.micronaut.context.env.PropertySourcePropertyResolver;
import io.micronaut.context.exceptions.ConfigurationException;
import io.micronaut.core.annotation.Internal;
import io.micronaut.core.convert.value.ConvertibleValues;
import io.micronaut.core.io.file.FileSystemResourceLoader;
import io.micronaut.core.io.scan.ClassPathResourceLoader;
import io.micronaut.core.naming.conventions.StringConvention;
import io.micronaut.core.order.OrderUtil;
import io.micronaut.core.util.ConnectionString;
import io.micronaut.discovery.consul.ConsulConfiguration;
import io.micronaut.discovery.imports.RemoteConfigImporterContextFactory;
import io.micronaut.discovery.imports.RemoteConfigImportOptionBinder;
import io.micronaut.discovery.config.ConfigDiscoveryConfiguration;
import io.micronaut.discovery.config.RetryablePropertySourceImporter;
import io.micronaut.discovery.consul.watch.WatchConfiguration;
import io.micronaut.retry.RetryPolicy;

import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;

import io.micronaut.context.ApplicationContext;
import io.micronaut.context.env.Environment;
import io.micronaut.context.env.EnvironmentPropertySource;
import org.jspecify.annotations.Nullable;

import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Property source importer for explicit Consul configuration paths.
 */
@Internal
public final class ConsulPropertySourceImporter extends RetryablePropertySourceImporter<ConsulPropertySourceImporter.ConsulImport> {

    private static final String CONFIG_IMPORT = "micronaut.config.import";
    private static final Pattern INDEXED_IMPORT = Pattern.compile("^micronaut\\.config\\.import\\[(\\d+)]$");
    private static final Pattern INDEXED_IMPORT_FIELD = Pattern.compile("^micronaut\\.config\\.import\\[(\\d+)]\\.(.+)$");
    private static final String PROVIDER_FIELD = "provider";
    private static final String RESOURCE_PATH = "resource-path";
    private static final String FILE_PROVIDER = "file";
    private static final String CLASSPATH_PROVIDER = "classpath";
    private static final String OPTIONAL_PREFIX = "optional:";
    // bounds the files read again to find the configuration that imports a file
    private static final int MAX_TRACED_IMPORTS = 64;
    private static final String PROVIDER = "consul";
    private static final String CONSUL_HOST = ConsulConfiguration.PREFIX + ".host";
    private static final String CONSUL_PORT = ConsulConfiguration.PREFIX + ".port";
    private static final String CONSUL_SECURE = ConsulConfiguration.PREFIX + ".secure";
    private static final String CONSUL_ACL_TOKEN = ConsulConfiguration.PREFIX + ".acl-token";
    private static final String CONSUL_CONFIG_FAIL_FAST = ConsulConfiguration.PREFIX + ".config.fail-fast";
    private static final String CONSUL_SSL = ConsulConfiguration.ConsulSslConfiguration.PREFIX;

    private final RemoteConfigImportOptionBinder optionBinder = new RemoteConfigImportOptionBinder();
    private final RemoteConfigImporterContextFactory contextFactory = new RemoteConfigImporterContextFactory();
    private final ConsulImportSupport importSupport = new ConsulImportSupport();
    private @Nullable ApplicationContext applicationContext;
    private @Nullable Map<String, Object> cachedContextProperties;

    @Override
    public String getProvider() {
        return PROVIDER;
    }

    @Override
    protected ConsulImport newImportDeclaration(ConnectionString connectionString, RetryPolicy retryPolicy) {
        Map<String, Object> properties = buildContextProperties(connectionString);
        properties.computeIfPresent(CONSUL_SECURE, (key, value) -> parseSecure(value));
        String format = String.valueOf(properties.getOrDefault(ConsulConfiguration.PREFIX + ".config.format", ConfigDiscoveryConfiguration.Format.NATIVE.name().toLowerCase(Locale.ENGLISH)));
        String datacenter = (String) properties.get(ConsulConfiguration.PREFIX + ".config.datacenter");
        boolean watchEnabled = Boolean.parseBoolean(connectionString.getOptions().getOrDefault("watch", "false"));
        return new ConsulImport(properties, format, datacenter, watchEnabled, connectionString.getPath(), connectionString.isOptional(), retryPolicy);
    }

    @Override
    protected ConsulImport newImportDeclaration(ConvertibleValues<Object> values, RetryPolicy retryPolicy) {
        String host = values.get("host", String.class)
            .filter(v -> !v.isBlank())
            .orElseThrow(() -> new ConfigurationException("Config import provider [consul] requires non-blank ['host']"));
        Integer port = values.get("port", Integer.class).orElse(8500);
        String path = values.get("path", String.class)
            .filter(v -> !v.isBlank())
            .orElseThrow(() -> new ConfigurationException("Config import provider [consul] requires non-blank ['path']"));
        String format = values.get("format", String.class)
            .orElse(ConfigDiscoveryConfiguration.Format.NATIVE.name().toLowerCase(Locale.ENGLISH));
        String datacenter = values.get("dc", String.class).orElse(null);
        boolean watchEnabled = values.get("watch", Boolean.class).orElse(false);

        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put(CONSUL_HOST, host);
        properties.put(CONSUL_PORT, port);
        properties.put(ConsulConfiguration.PREFIX + ".config.format", format);
        if (datacenter != null) {
            properties.put(ConsulConfiguration.PREFIX + ".config.datacenter", datacenter);
        }
        if (values.contains("secure")) {
            // an explicit null must be rejected too, get returns an empty Optional for it
            properties.put(CONSUL_SECURE, parseSecure(values.get("secure", Object.class).orElse(null)));
        }
        values.get("acl-token", String.class).ifPresent(v -> properties.put(CONSUL_ACL_TOKEN, v));
        values.get("fail-fast", Boolean.class).ifPresent(v -> properties.put(CONSUL_CONFIG_FAIL_FAST, v));
        values.get("read-timeout", String.class).ifPresent(v -> properties.put("micronaut.http.services.consul.read-timeout", v));
        values.get("connect-timeout", String.class).ifPresent(v -> properties.put("micronaut.http.services.consul.connect-timeout", v));

        return new ConsulImport(properties, format, datacenter, watchEnabled, path, values.get("optional", Boolean.class).orElse(false), retryPolicy);
    }

    @Override
    protected Optional<PropertySource> importRetryablePropertySource(ImportContext<ConsulImport> context) {
        ConsulImport declaration = context.importDeclaration();
        Map<String, Object> properties = declaration.properties();
        String format = declaration.format();
        String datacenter = declaration.datacenter();

        ApplicationContext importerContext = getOrCreateContext(withClientSsl(properties, context));
        String importPath = declaration.path();
        Map<String, Object> imported = importSupport.load(importerContext, importPath, format, datacenter);
        if (imported.isEmpty()) {
            return Optional.empty();
        }
        boolean watchEnabled = declaration.watchEnabled();
        String propertySourceName;
        if (watchEnabled) {
            propertySourceName = importPath;
        } else if (context.connectionString() != null) {
            propertySourceName = context.getCanonicalLocation();
        } else {
            propertySourceName = getProvider() + "://" + importPath;
        }
        if (watchEnabled) {
            String watchPath = importSupport.resolveWatchPath(importPath, format, imported).orElse(null);
            imported.put(WatchConfiguration.PREFIX + ".enabled", true);
            imported.putAll(properties.entrySet().stream()
                .filter(e -> e.getKey().equals(CONSUL_HOST)
                    || e.getKey().equals(CONSUL_PORT)
                    || e.getKey().equals(CONSUL_SECURE))
                .collect(java.util.stream.Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue)));
            if (watchPath != null) {
                imported.put(WatchConfiguration.IMPORTED_PATHS, watchPath);
            }
            imported.put(WatchConfiguration.IMPORTED_FORMAT, normalizeWatchFormat(format));
        }
        return Optional.of(PropertySource.of(propertySourceName, imported, EnvironmentPropertySource.POSITION + 100));
    }

    @Override
    protected void closeRetryableImporter() {
        if (applicationContext != null) {
            applicationContext.close();
            applicationContext = null;
            cachedContextProperties = null;
        }
    }

    /**
     * A typo must not silently select HTTP, as the boolean conversion maps any unrecognized value to {@code false}.
     */
    private static boolean parseSecure(@Nullable Object value) {
        String text = String.valueOf(value).trim();
        if ("true".equalsIgnoreCase(text)) {
            return true;
        }
        if ("false".equalsIgnoreCase(text)) {
            return false;
        }
        throw new ConfigurationException("Config import provider [consul] option ['secure'] must be true or false, but was: " + text);
    }

    private Map<String, Object> buildContextProperties(ConnectionString connectionString) {
        Map<String, Object> properties = new LinkedHashMap<>();
        ConnectionString.HostPort hostPort = connectionString.getHosts().getFirst();
        properties.put(CONSUL_HOST, hostPort.host());
        if (hostPort.port() != null) {
            properties.put(CONSUL_PORT, hostPort.port());
        }
        properties.putAll(optionBinder.bind(connectionString));
        return properties;
    }

    /**
     * The importer context only sees the import declaration, so reuse the {@code consul.client.ssl.*} settings of the
     * importing configuration for the Consul HTTP client.
     */
    private static Map<String, Object> withClientSsl(Map<String, Object> properties, ImportContext<?> context) {
        Map<String, Object> ssl = resolveClientSsl(context);
        if (ssl.isEmpty()) {
            return properties;
        }
        Map<String, Object> merged = new LinkedHashMap<>();
        ssl.forEach((key, value) -> {
            if (value != null) {
                merged.put(CONSUL_SSL + '.' + key, value);
            }
        });
        merged.putAll(properties);
        return merged;
    }

    /**
     * Imports are resolved before the environment indexes its property sources, so the settings cannot be read from
     * the environment itself: resolve them from its registered property sources, in their order of precedence and
     * with their conventions, so environment variables bind as well. A file imported by them that declares this import
     * is not one of them yet, so it is read again.
     */
    private static Map<String, Object> resolveClientSsl(ImportContext<?> context) {
        Environment environment = context.environment();
        List<PropertySource> sources = new ArrayList<>(environment.getPropertySources());
        Optional<PropertySource> declaring = declaringSource(context, sources);
        try {
            if (declaring.isPresent()) {
                sources.add(atImportTier(context, declaring.get(), sources));
            }
            // stable: a file read again at the tier of a source comes after it, so it overrides it, as imports do
            OrderUtil.sortOrdered(sources);
            try (PropertySourcePropertyResolver resolver = resolverOf(environment, sources)) {
                return resolver.getProperties(CONSUL_SSL, StringConvention.HYPHENATED);
            }
        } catch (ConfigurationException e) {
            throw e;
        } catch (Exception e) {
            throw new ConfigurationException("Error resolving the [" + CONSUL_SSL + "] settings for the Consul config import: " + e.getMessage(), e);
        }
    }

    /**
     * @return A resolver of the given sources, added in their order
     */
    private static PropertySourcePropertyResolver resolverOf(Environment environment, List<PropertySource> sources) {
        PropertySourcePropertyResolver resolver = new PropertySourcePropertyResolver(environment.getConversionService(), false, environment.getClassLoader());
        sources.stream().sorted(OrderUtil.COMPARATOR).forEach(resolver::addPropertySource);
        return resolver;
    }

    /**
     * The file that declares this import when it is itself imported, rather than one of the property sources of the
     * environment, read again from its location. Imports from other providers are not read again.
     */
    private static Optional<PropertySource> declaringSource(ImportContext<?> context, List<PropertySource> sources) {
        PropertySource.Origin origin = context.parentOrigin();
        String location = origin == null ? null : origin.location();
        if (location == null || sources.stream().anyMatch(source -> location.equals(source.getOrigin().location()))) {
            return Optional.empty();
        }
        // the location names a structured import by its declaration, so it is read from the import that names it so
        TracedImport declaring = sources.stream()
            .map(source -> importLeadingTo(context, source, location, sources))
            .flatMap(Optional::stream)
            .findFirst()
            .orElseGet(() -> new TracedImport(location, location));
        return readImportedFile(context, declaring);
    }

    /**
     * Reads a file or classpath resource imported by a configuration again, named as Core names it.
     */
    private static Optional<PropertySource> readImportedFile(ImportContext<?> context, TracedImport imported) {
        String read = imported.read();
        String name = imported.location();
        PropertySource.Origin origin = PropertySource.Origin.of(name);
        if (read.startsWith(FileSystemResourceLoader.PREFIX)) {
            return context.importPropertySource(FileSystemResourceLoader.defaultLoader(),
                read.substring(FileSystemResourceLoader.PREFIX.length()), name, origin);
        }
        if (read.startsWith(ClassPathResourceLoader.PREFIX)) {
            return context.importClasspathPropertySource(read.substring(ClassPathResourceLoader.PREFIX.length()),
                name, origin, false);
        }
        return Optional.empty();
    }

    /**
     * An imported file has the order of the source of the environment whose imports led to it, not the order it is
     * read with again. That source is found by following the file and classpath imports of the sources; when several
     * lead to the file, the highest of their orders is taken, as the file then overrides them all. When none does,
     * for example through the import of another provider, the lowest order of the sources that declare imports is
     * taken, so the file read again never overrides a source that takes precedence over it.
     */
    private static PropertySource atImportTier(ImportContext<?> context, PropertySource declaring, List<PropertySource> sources) {
        String location = declaring.getOrigin().location();
        int tier = sources.stream()
            .filter(source -> importsLeadTo(context, source, location, sources))
            .mapToInt(PropertySource::getOrder)
            .max()
            .orElseGet(() -> sources.stream()
                .filter(source -> !importLocations(context, source, sources).isEmpty())
                .mapToInt(PropertySource::getOrder)
                .min()
                .orElse(AbstractPropertySourceLoader.DEFAULT_POSITION));
        return atOrder(declaring, tier);
    }

    private static PropertySource atOrder(PropertySource source, int order) {
        Map<String, Object> values = new LinkedHashMap<>();
        source.forEach(key -> values.put(key, source.get(key)));
        return PropertySource.of(source.getName(), values, source.getOrigin(), order);
    }

    /**
     * Whether the file and classpath imports of the given source, or of the files it imports, import the location.
     * As Core does, the imports a source declares are resolved when it is read, and each is followed depth-first
     * before the next: a file imported by the source is placed at its precedence, so the placeholders of the imports
     * of a later file also resolve against the properties of the files imported before it, their imports included.
     */
    private static boolean importsLeadTo(ImportContext<?> context, PropertySource root, String location, List<PropertySource> sources) {
        return importLeadingTo(context, root, location, sources).isPresent();
    }

    /**
     * The import of the given source, or of the files it imports, that imports the location.
     */
    private static Optional<TracedImport> importLeadingTo(ImportContext<?> context, PropertySource root, String location,
                                                         List<PropertySource> sources) {
        List<PropertySource> traced = new ArrayList<>(sources);
        return leadsTo(context, root.getOrder(), importLocations(context, root, traced), location, traced, new HashSet<>());
    }

    private static Optional<TracedImport> leadsTo(ImportContext<?> context, int order, List<TracedImport> imports, String location,
                                                  List<PropertySource> traced, Set<String> visited) {
        for (TracedImport imported : imports) {
            if (imported.location().equals(location)) {
                return Optional.of(imported);
            }
            if (visited.size() >= MAX_TRACED_IMPORTS || !visited.add(imported.location())) {
                continue;
            }
            Optional<PropertySource> file = readImportedFile(context, imported);
            if (file.isPresent()) {
                PropertySource atRoot = atOrder(file.get(), order);
                // after the sources of the same order, so it overrides them, as an import does
                traced.add(atRoot);
                Optional<TracedImport> found = leadsTo(context, order, importLocations(context, atRoot, traced), location, traced, visited);
                if (found.isPresent()) {
                    return found;
                }
            }
        }
        return Optional.empty();
    }

    /**
     * The locations of the file and classpath imports a source declares, as the origins of the imported files name
     * them: their placeholders expanded against the given sources, and resolved against the location of the source
     * when they are relative.
     */
    private static List<TracedImport> importLocations(ImportContext<?> context, PropertySource source, List<PropertySource> sources) {
        // as Core does, the fields of a structured declaration are grouped, and indexed declarations are imported in
        // the order of their index
        Object root = null;
        Map<String, Object> structuredRoot = new LinkedHashMap<>();
        Map<Integer, Object> indexed = new TreeMap<>();
        Map<Integer, Map<String, Object>> indexedStructured = new TreeMap<>();
        for (String key : source) {
            Matcher index = INDEXED_IMPORT.matcher(key);
            Matcher indexedField = INDEXED_IMPORT_FIELD.matcher(key);
            if (key.equals(CONFIG_IMPORT)) {
                root = source.get(key);
            } else if (key.startsWith(CONFIG_IMPORT + '.')) {
                structuredRoot.put(key.substring(CONFIG_IMPORT.length() + 1), source.get(key));
            } else if (index.matches()) {
                indexed.put(Integer.parseInt(index.group(1)), source.get(key));
            } else if (indexedField.matches()) {
                indexedStructured.computeIfAbsent(Integer.parseInt(indexedField.group(1)), i -> new LinkedHashMap<>())
                    .put(indexedField.group(2), source.get(key));
            }
        }
        if (root == null && !structuredRoot.isEmpty()) {
            root = structuredRoot;
        }
        List<Object> declarations = new ArrayList<>();
        if (root instanceof Iterable<?> values) {
            values.forEach(declarations::add);
        } else if (root != null) {
            declarations.add(root);
        }
        declarations.addAll(indexed.values());
        declarations.addAll(indexedStructured.values());
        List<TracedImport> locations = new ArrayList<>();
        if (declarations.isEmpty()) {
            // the sources are only indexed to expand the placeholders of a source that declares imports
            return locations;
        }
        Environment environment = context.environment();
        try (PropertySourcePropertyResolver resolver = resolverOf(environment, sources);
             DefaultPropertyPlaceholderResolver placeholders = new DefaultPropertyPlaceholderResolver(resolver, environment.getConversionService())) {
            String parent = source.getOrigin().location();
            for (Object declaration : declarations) {
                importLocation(declaration, parent, placeholders).ifPresent(locations::add);
            }
        } catch (ConfigurationException e) {
            throw e;
        } catch (Exception e) {
            throw new ConfigurationException("Error tracing the imports of [" + source.getName() + "] for the Consul config import: " + e.getMessage(), e);
        }
        return locations;
    }

    private static Optional<TracedImport> importLocation(@Nullable Object value, @Nullable String parent, PropertyPlaceholderResolver placeholders) {
        if (value == null) {
            return Optional.empty();
        }
        if (value instanceof Map<?, ?> fields) {
            return structuredImport(fields, placeholders);
        }
        // a location whose placeholders cannot be resolved is not followed
        String declaration = placeholders.resolvePlaceholders(value.toString().trim()).orElse(null);
        if (declaration == null) {
            return Optional.empty();
        }
        if (declaration.startsWith(OPTIONAL_PREFIX)) {
            declaration = declaration.substring(OPTIONAL_PREFIX.length());
        }
        if (!declaration.startsWith(FileSystemResourceLoader.PREFIX) && !declaration.startsWith(ClassPathResourceLoader.PREFIX)) {
            return Optional.empty();
        }
        try {
            return Optional.ofNullable(canonicalLocation(ConnectionString.parse(declaration), parent))
                .map(location -> new TracedImport(location, location));
        } catch (RuntimeException e) {
            // a declaration Core rejects is not followed
            return Optional.empty();
        }
    }

    /**
     * A structured file or classpath import, such as {@code provider: file} with a {@code resource-path}. Core names
     * the imported source by the provider and the fields of the declaration, and reads it from its resource path.
     */
    private static Optional<TracedImport> structuredImport(Map<?, ?> fields, PropertyPlaceholderResolver placeholders) {
        Map<String, Object> values = new TreeMap<>();
        for (Map.Entry<?, ?> field : fields.entrySet()) {
            Object value = field.getValue();
            if (value instanceof CharSequence text) {
                // a declaration whose placeholders cannot be resolved is not followed
                value = placeholders.resolvePlaceholders(text.toString()).orElse(null);
                if (value == null) {
                    return Optional.empty();
                }
            }
            values.put(String.valueOf(field.getKey()), value);
        }
        Object provider = values.get(PROVIDER_FIELD);
        Object resourcePath = values.get(RESOURCE_PATH);
        boolean file = FILE_PROVIDER.equals(provider);
        if (!file && !CLASSPATH_PROVIDER.equals(provider) || !(resourcePath instanceof String path) || path.isBlank()) {
            return Optional.empty();
        }
        String read;
        try {
            Path normalized = Path.of(path).normalize();
            for (Path segment : normalized) {
                if ("..".equals(segment.toString())) {
                    // Core rejects the declaration
                    return Optional.empty();
                }
            }
            if (file) {
                read = FileSystemResourceLoader.PREFIX + normalized;
            } else if (path.startsWith("/")) {
                return Optional.empty();
            } else {
                read = ClassPathResourceLoader.PREFIX + normalized.toString().replace('\\', '/');
            }
        } catch (InvalidPathException e) {
            return Optional.empty();
        }
        Map<String, Object> identity = new TreeMap<>(values);
        identity.remove("optional");
        return Optional.of(new TracedImport(provider + ":" + identityValue(identity), read));
    }

    /**
     * The value of a declaration field as Core writes it in the name of a structured import.
     */
    private static @Nullable Object identityValue(@Nullable Object value) {
        if (value instanceof Map<?, ?> map) {
            Map<Object, Object> normalized = new LinkedHashMap<>(map.size());
            map.forEach((key, entry) -> normalized.put(key, identityValue(entry)));
            return normalized;
        }
        if (value instanceof Iterable<?> iterable) {
            List<Object> normalized = new ArrayList<>();
            iterable.forEach(entry -> normalized.add(identityValue(entry)));
            return normalized;
        }
        if (value instanceof Object[] array) {
            return Arrays.stream(array).map(ConsulPropertySourceImporter::identityValue).toList();
        }
        return value;
    }

    /**
     * The location Core names a file or classpath import with, relative ones resolved against the location of the
     * declaring source.
     */
    private static @Nullable String canonicalLocation(ConnectionString declaration, @Nullable String parent) {
        String path = declaration.getCanonicalPath();
        if ("file".equalsIgnoreCase(declaration.getProtocol())) {
            if (path.startsWith("/")) {
                return FileSystemResourceLoader.PREFIX + Path.of(path).normalize().toString().replace('\\', '/');
            }
            if (!declaration.getHosts().isEmpty() || parent == null) {
                return null;
            }
            String base;
            if (parent.startsWith(FileSystemResourceLoader.PREFIX)) {
                base = parent.substring(FileSystemResourceLoader.PREFIX.length());
            } else if (Path.of(parent).isAbsolute()) {
                base = parent;
            } else {
                return null;
            }
            Path basePath = Path.of(base).normalize();
            Path directory = base.endsWith("/") || basePath.getParent() == null ? basePath : basePath.getParent();
            return FileSystemResourceLoader.PREFIX + directory.resolve(path).normalize().toString().replace('\\', '/');
        }
        if (path.startsWith("/") || !declaration.getHosts().isEmpty()) {
            return null;
        }
        String directory = "";
        if (parent != null && parent.startsWith(ClassPathResourceLoader.PREFIX)) {
            String parentPath = normalizeClasspath(parent.substring(ClassPathResourceLoader.PREFIX.length()));
            int slash = parentPath.lastIndexOf('/');
            directory = slash >= 0 ? parentPath.substring(0, slash + 1) : "";
        }
        return ClassPathResourceLoader.PREFIX + normalizeClasspath(directory + path);
    }

    private static String normalizeClasspath(String path) {
        String normalized = path.replace('\\', '/');
        while (normalized.startsWith("/")) {
            normalized = normalized.substring(1);
        }
        while (normalized.contains("//")) {
            normalized = normalized.replace("//", "/");
        }
        return Path.of(normalized).normalize().toString().replace('\\', '/');
    }

    private ApplicationContext getOrCreateContext(Map<String, Object> properties) {
        if (applicationContext == null || !properties.equals(cachedContextProperties)) {
            close();
            cachedContextProperties = new LinkedHashMap<>(properties);
            applicationContext = contextFactory.build(properties);
        }
        return applicationContext;
    }

    private String normalizeWatchFormat(String format) {
        return switch (format.toLowerCase(Locale.ENGLISH)) {
            case RemoteConfigImportOptionBinder.FORMAT_YML, RemoteConfigImportOptionBinder.FORMAT_YAML -> ConfigDiscoveryConfiguration.Format.YAML.name();
            case RemoteConfigImportOptionBinder.FORMAT_JSON -> ConfigDiscoveryConfiguration.Format.JSON.name();
            case RemoteConfigImportOptionBinder.FORMAT_PROPERTIES -> ConfigDiscoveryConfiguration.Format.PROPERTIES.name();
            case RemoteConfigImportOptionBinder.FORMAT_NATIVE -> ConfigDiscoveryConfiguration.Format.NATIVE.name();
            default -> format.toUpperCase(Locale.ENGLISH);
        };
    }

    /**
     * Typed Consul import declaration.
     *
     * @param properties The importer child-context properties
     * @param format The Consul config format
     * @param datacenter The optional Consul datacenter
     * @param watchEnabled Whether importer-driven watch refresh is enabled
     * @param path The explicit Consul import path
     * @param optional Whether the import is optional
     * @param retryPolicy The resolved import retry policy
     */
    public record ConsulImport(Map<String, Object> properties,
                               String format,
                               @Nullable String datacenter,
                               boolean watchEnabled,
                               String path,
                               boolean optional,
                               RetryPolicy retryPolicy) {
    }

    /**
     * A file or classpath import a source declares.
     *
     * @param location The location Core names the imported source with
     * @param read     The location the source is read from
     */
    private record TracedImport(String location, String read) {
    }
}
