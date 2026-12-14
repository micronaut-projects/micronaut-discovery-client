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
package io.micronaut.discovery.imports;

import io.micronaut.context.env.AbstractPropertySourceLoader;
import io.micronaut.context.env.DefaultPropertyPlaceholderResolver;
import io.micronaut.context.env.Environment;
import io.micronaut.context.env.PropertyPlaceholderResolver;
import io.micronaut.context.env.PropertySource;
import io.micronaut.context.env.PropertySourceImporter;
import io.micronaut.context.env.PropertySourcePropertyResolver;
import io.micronaut.context.exceptions.ConfigurationException;
import io.micronaut.core.annotation.Internal;
import io.micronaut.core.io.file.FileSystemResourceLoader;
import io.micronaut.core.io.scan.ClassPathResourceLoader;
import io.micronaut.core.order.OrderUtil;
import io.micronaut.core.util.ConnectionString;
import org.jspecify.annotations.Nullable;

import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The configuration of the application that declares a remote configuration import. Imports are resolved before the
 * environment indexes its property sources, and a file imported by them that declares the import is not one of them
 * yet, so it is read again.
 *
 * @since 5.3.0
 */
@Internal
public final class RemoteConfigImportSources {

    private static final String CONFIG_IMPORT = "micronaut.config.import";
    private static final Pattern INDEXED_IMPORT = Pattern.compile("^micronaut\\.config\\.import\\[(\\d+)]$");
    private static final Pattern INDEXED_IMPORT_FIELD = Pattern.compile("^micronaut\\.config\\.import\\[(\\d+)]\\.(.+)$");
    private static final String PROVIDER_FIELD = "provider";
    private static final String RESOURCE_PATH = "resource-path";
    private static final String FILE_PROVIDER = "file";
    private static final String CLASSPATH_PROVIDER = "classpath";
    private static final String OPTIONAL_PREFIX = "optional:";

    private RemoteConfigImportSources() {
    }

    /**
     * @param context The import context
     * @return The property sources of the environment, and the file that declares the import when it is itself
     * imported, in their order of precedence
     */
    public static List<PropertySource> of(PropertySourceImporter.ImportContext<?> context) {
        Environment environment = context.environment();
        List<PropertySource> sources = new ArrayList<>(environment.getPropertySources());
        declaringSource(context, sources).ifPresent(sources::add);
        // stable: a file read again at the tier of a source comes after it, so it overrides it, as imports do
        OrderUtil.sortOrdered(sources);
        return sources;
    }

    /**
     * @param context The import context
     * @return The property sources of {@link #of(PropertySourceImporter.ImportContext)}, and the files and classpath
     * resources they import, each at the order of the source whose imports lead to it, after it. Core resolves the
     * imports of the environment before an import of another provider, and does not add them to the environment.
     */
    public static List<PropertySource> withImportedFiles(PropertySourceImporter.ImportContext<?> context) {
        List<PropertySource> sources = of(context);
        List<PropertySource> traced = new ArrayList<>(sources);
        Set<String> visited = new HashSet<>();
        for (PropertySource source : sources) {
            addImportedFiles(context, source.getOrder(), importLocations(context, source, traced), traced, visited);
        }
        // stable: an imported file comes after the source of the same order that imports it, so it overrides it
        OrderUtil.sortOrdered(traced);
        return traced;
    }

    private static void addImportedFiles(PropertySourceImporter.ImportContext<?> context, int order, List<TracedImport> imports,
                                         List<PropertySource> traced, Set<String> visited) {
        for (TracedImport imported : imports) {
            // as Core does, each file is read once, which also ends an import cycle
            if (visited.add(imported.location())) {
                Optional<PropertySource> file = readImportedFile(context, imported);
                if (file.isPresent()) {
                    PropertySource atRoot = atOrder(file.get(), order);
                    traced.add(atRoot);
                    addImportedFiles(context, order, importLocations(context, atRoot, traced), traced, visited);
                }
            }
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
     * <p>
     * The file has the order of the source of the environment whose imports led to it, not the order it is read with
     * again. That source is found by following the file and classpath imports of the sources, once for each source;
     * when several lead to the file, the highest of their orders is taken, as the file then overrides them all. When
     * none does, for example through the import of another provider, the lowest order of the sources that declare
     * imports is taken, so the file read again never overrides a source that takes precedence over it.
     */
    private static Optional<PropertySource> declaringSource(PropertySourceImporter.ImportContext<?> context, List<PropertySource> sources) {
        PropertySource.Origin origin = context.parentOrigin();
        String location = origin == null ? null : origin.location();
        if (location == null || sources.stream().anyMatch(source -> location.equals(source.getOrigin().location()))) {
            return Optional.empty();
        }
        // the location names a structured import by its declaration, so it is read from the import that names it so
        TracedImport declaring = null;
        OptionalInt tier = OptionalInt.empty();
        for (PropertySource source : sources) {
            Optional<TracedImport> imported = importLeadingTo(context, source, location, sources);
            if (imported.isPresent()) {
                if (declaring == null) {
                    declaring = imported.get();
                }
                tier = OptionalInt.of(Math.max(tier.orElse(Integer.MIN_VALUE), source.getOrder()));
            }
        }
        OptionalInt importTier = tier;
        return readImportedFile(context, declaring == null ? new TracedImport(location, location) : declaring)
            .map(file -> atOrder(file, importTier.orElseGet(() -> sources.stream()
                .filter(source -> !importLocations(context, source, sources).isEmpty())
                .mapToInt(PropertySource::getOrder)
                .min()
                .orElse(AbstractPropertySourceLoader.DEFAULT_POSITION))));
    }

    /**
     * Reads a file or classpath resource imported by a configuration again, named as Core names it.
     */
    private static Optional<PropertySource> readImportedFile(PropertySourceImporter.ImportContext<?> context, TracedImport imported) {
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

    private static PropertySource atOrder(PropertySource source, int order) {
        Map<String, Object> values = new LinkedHashMap<>();
        source.forEach(key -> values.put(key, source.get(key)));
        return PropertySource.of(source.getName(), values, source.getOrigin(), order);
    }

    /**
     * The import of the given source, or of the files it imports, that imports the location.
     * As Core does, the imports a source declares are resolved when it is read, and each is followed depth-first
     * before the next: a file imported by the source is placed at its precedence, so the placeholders of the imports
     * of a later file also resolve against the properties of the files imported before it, their imports included.
     */
    private static Optional<TracedImport> importLeadingTo(PropertySourceImporter.ImportContext<?> context, PropertySource root, String location,
                                                         List<PropertySource> sources) {
        List<PropertySource> traced = new ArrayList<>(sources);
        return leadsTo(context, root.getOrder(), importLocations(context, root, traced), location, traced, new HashSet<>());
    }

    private static Optional<TracedImport> leadsTo(PropertySourceImporter.ImportContext<?> context, int order, List<TracedImport> imports, String location,
                                                  List<PropertySource> traced, Set<String> visited) {
        for (TracedImport imported : imports) {
            if (imported.location().equals(location)) {
                return Optional.of(imported);
            }
            // as Core does, each file is followed once, which also ends the trace of an import cycle
            if (!visited.add(imported.location())) {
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
    private static List<TracedImport> importLocations(PropertySourceImporter.ImportContext<?> context, PropertySource source, List<PropertySource> sources) {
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
            throw new ConfigurationException("Error tracing the imports of [" + source.getName() + "] for the config import: " + e.getMessage(), e);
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
        try {
            ConnectionString parsed = ConnectionString.parse(declaration);
            // Core finds the provider of a declaration whatever its case, and names the import with it in lower case
            String protocol = parsed.getProtocol();
            if (!FILE_PROVIDER.equalsIgnoreCase(protocol) && !CLASSPATH_PROVIDER.equalsIgnoreCase(protocol)) {
                return Optional.empty();
            }
            return Optional.ofNullable(canonicalLocation(parsed, parent))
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
        // Core finds the provider of a declaration whatever its case, and names the import by the provider as written
        boolean file = provider instanceof String name && FILE_PROVIDER.equalsIgnoreCase(name);
        if (!file && !(provider instanceof String name && CLASSPATH_PROVIDER.equalsIgnoreCase(name)) || !(resourcePath instanceof String path) || path.isBlank()) {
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
            return Arrays.stream(array).map(RemoteConfigImportSources::identityValue).toList();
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

    /**
     * A file or classpath import a source declares.
     *
     * @param location The location Core names the imported source with
     * @param read     The location the source is read from
     */
    private record TracedImport(String location, String read) {
    }
}
