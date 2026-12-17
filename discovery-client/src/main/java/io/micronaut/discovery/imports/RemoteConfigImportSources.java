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
import io.micronaut.context.env.ImportCapablePropertySource;
import io.micronaut.context.env.PropertyPlaceholderResolver;
import io.micronaut.context.env.PropertySource;
import io.micronaut.context.env.PropertySourceImporter;
import io.micronaut.context.env.PropertySourcePropertyResolver;
import io.micronaut.context.exceptions.ConfigurationException;
import io.micronaut.core.annotation.Internal;
import io.micronaut.core.convert.value.ConvertibleValues;
import io.micronaut.core.io.file.FileSystemResourceLoader;
import io.micronaut.core.io.scan.ClassPathResourceLoader;
import io.micronaut.core.order.OrderUtil;
import io.micronaut.core.util.ConnectionString;
import org.jspecify.annotations.Nullable;

import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Predicate;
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
     * @return The identity of a scalar declaration, as Core identifies it: its canonical form, whether it is optional
     * left out
     */
    private static String scalarIdentityOf(ConnectionString declaration) {
        String canonical = declaration.getCanonicalForm();
        return canonical.startsWith(OPTIONAL_PREFIX) ? canonical.substring(OPTIONAL_PREFIX.length()) : canonical;
    }

    /**
     * @return The fields of a structured declaration that identify it, as Core identifies it: all of them as written,
     * the provider included, but whether it is optional
     */
    private static Map<String, String> identityOf(Map<?, ?> fields) {
        Map<String, String> identity = new TreeMap<>();
        fields.forEach((name, value) -> {
            String field = String.valueOf(name);
            if (!"optional".equals(field)) {
                identity.put(field, String.valueOf(identityValue(value)));
            }
        });
        return identity;
    }

    /**
     * The configuration visible to an import when Core resolves it: the property sources of the environment, and the
     * file and classpath resources imported before it, which Core does not add to the environment.
     * <p>
     * As Core does, the property sources of the environment are followed in turn, and the imports each declares
     * depth-first, in the order they are declared. A file is imported once for each source of the environment whose
     * imports lead to it, at the order of that source, after it. The trace ends at the declaration of the import, for
     * the source Core resolves it for, so the files imported after it are not visible to it. When the declaration is
     * not found, all imported files are.
     *
     * @param context     The import context
     * @param provider    The provider of the import
     * @param occurrences The declarations the importer created in this load, and the times Core resolved them
     * @return The property sources visible to the import, in their order of precedence
     */
    public static List<PropertySource> withImportedFiles(PropertySourceImporter.ImportContext<?> context, String provider,
                                                         Occurrences occurrences) {
        Occurrence occurrence = occurrences.of(context);
        Map<String, String> declared = occurrences.fieldsOf(context);
        Predicate<Map<String, Object>> structured = fields -> declared != null && declared.equals(identityOf(fields));
        List<PropertySource> roots = new ArrayList<>(context.environment().getPropertySources());
        List<PropertySource> traced = new ArrayList<>(roots);
        PropertySource.Origin parentOrigin = context.parentOrigin();
        Trace trace = new Trace(context, provider, structured, parentOrigin == null ? null : parentOrigin.location(), occurrence);
        for (PropertySource root : roots) {
            // as Core does, the imports of a source are followed once for that source
            trace.nextRoot();
            if (addImportedFiles(trace, root, root.getOrder(), traced, new HashSet<>())) {
                break;
            }
        }
        // stable: an imported file comes after the source of the same order that imports it, so it overrides it
        OrderUtil.sortOrdered(traced);
        return traced;
    }

    /**
     * @return Whether the declaration of the import was reached
     */
    private static boolean addImportedFiles(Trace trace, PropertySource source, int order, List<PropertySource> traced, Set<Object> visited) {
        if (!(source instanceof ImportCapablePropertySource)) {
            // Core reads no imports from it
            return false;
        }
        PropertySourceImporter.ImportContext<?> context = trace.context();
        boolean declaring = source.getOrigin().location().equals(trace.parent());
        for (Object declared : declaredImports(context, source, traced)) {
            if (declared instanceof RemoteImport remote) {
                if (declaring && remote.isImportOf(trace) && trace.matched()) {
                    return true;
                }
            } else if (declared instanceof TracedImport imported && visited.add(imported.location())
                && addImportedFile(trace, imported, order, traced, visited)) {
                // each file is read once for a source, which also ends an import cycle
                return true;
            }
        }
        return false;
    }

    /**
     * Adds an imported file and the files it imports in turn.
     *
     * @return Whether the declaration of the import was reached
     */
    private static boolean addImportedFile(Trace trace, TracedImport imported, int order, List<PropertySource> traced, Set<Object> visited) {
        Optional<PropertySource> file = readImportedFile(trace.context(), imported);
        if (file.isEmpty()) {
            return false;
        }
        PropertySource atRoot = atOrder(file.get(), order);
        traced.add(atRoot);
        return addImportedFiles(trace, atRoot, order, traced, visited);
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
        List<TracedImport> locations = new ArrayList<>();
        for (Object declared : declaredImports(context, source, sources)) {
            if (declared instanceof TracedImport imported) {
                locations.add(imported);
            }
        }
        return locations;
    }

    /**
     * The imports a source declares, in the order Core imports them: the file and classpath imports as
     * {@link TracedImport}, and the imports of other providers as {@link RemoteImport}.
     */
    private static List<Object> declaredImports(PropertySourceImporter.ImportContext<?> context, PropertySource source, List<PropertySource> sources) {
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
        List<Object> locations = new ArrayList<>();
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

    private static Optional<Object> importLocation(@Nullable Object value, @Nullable String parent, PropertyPlaceholderResolver placeholders) {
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
        String full = declaration;
        if (declaration.startsWith(OPTIONAL_PREFIX)) {
            declaration = declaration.substring(OPTIONAL_PREFIX.length());
        }
        try {
            ConnectionString parsed = ConnectionString.parse(declaration);
            // Core finds the provider of a declaration whatever its case, and names the import with it in lower case
            String protocol = parsed.getProtocol();
            if (!FILE_PROVIDER.equalsIgnoreCase(protocol) && !CLASSPATH_PROVIDER.equalsIgnoreCase(protocol)) {
                // Core parses the declaration as written, with its optional prefix
                return Optional.of(new RemoteImport(protocol, ConnectionString.parse(full), null));
            }
            return Optional.ofNullable(canonicalLocation(parsed, parent))
                .map(location -> new TracedImport(location, location));
        } catch (RuntimeException _) {
            // a declaration Core rejects is not followed
            return Optional.empty();
        }
    }

    /**
     * A structured file or classpath import, such as {@code provider: file} with a {@code resource-path}. Core names
     * the imported source by the provider and the fields of the declaration, and reads it from its resource path.
     */
    private static Optional<Object> structuredImport(Map<?, ?> fields, PropertyPlaceholderResolver placeholders) {
        Map<String, Object> values = resolvedFields(fields, placeholders);
        if (values == null) {
            // a declaration whose placeholders cannot be resolved is not followed
            return Optional.empty();
        }
        Object provider = values.get(PROVIDER_FIELD);
        if (!(provider instanceof String name)) {
            return Optional.empty();
        }
        // Core finds the provider of a declaration whatever its case, and names the import by the provider as written
        boolean file = FILE_PROVIDER.equalsIgnoreCase(name);
        if (!file && !CLASSPATH_PROVIDER.equalsIgnoreCase(name)) {
            return Optional.of(new RemoteImport(name, null, values));
        }
        if (!(values.get(RESOURCE_PATH) instanceof String path) || path.isBlank()) {
            return Optional.empty();
        }
        String read = readLocation(path, file);
        if (read == null) {
            return Optional.empty();
        }
        Map<String, Object> identity = new TreeMap<>(values);
        identity.remove("optional");
        return Optional.of(new TracedImport(name + ":" + identityValue(identity), read));
    }

    /**
     * @return The fields of a structured declaration with their placeholders resolved, or {@code null} when a
     * placeholder cannot be resolved
     */
    private static @Nullable Map<String, Object> resolvedFields(Map<?, ?> fields, PropertyPlaceholderResolver placeholders) {
        Map<String, Object> values = new TreeMap<>();
        for (Map.Entry<?, ?> field : fields.entrySet()) {
            Object value = field.getValue();
            if (value instanceof CharSequence text) {
                value = placeholders.resolvePlaceholders(text.toString()).orElse(null);
                if (value == null) {
                    return null;
                }
            }
            values.put(String.valueOf(field.getKey()), value);
        }
        return values;
    }

    /**
     * @return The location Core reads the resource path of a structured file or classpath import from, or
     * {@code null} when Core rejects the path
     */
    private static @Nullable String readLocation(String path, boolean file) {
        try {
            Path normalized = Path.of(path).normalize();
            for (Path segment : normalized) {
                if ("..".equals(segment.toString())) {
                    // Core rejects the declaration
                    return null;
                }
            }
            if (file) {
                return FileSystemResourceLoader.PREFIX + normalized;
            }
            if (path.startsWith("/")) {
                return null;
            }
            return ClassPathResourceLoader.PREFIX + normalized.toString().replace('\\', '/');
        } catch (InvalidPathException _) {
            return null;
        }
    }

    /**
     * The value of a declaration field as Core writes it in the name of a structured import.
     */
    private static @Nullable Object identityValue(@Nullable Object value) {
        if (value instanceof Map<?, ?> map) {
            Map<Object, Object> normalized = LinkedHashMap.newLinkedHashMap(map.size());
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
            return fileLocation(declaration, path, parent);
        }
        if (path.startsWith("/") || !declaration.getHosts().isEmpty()) {
            return null;
        }
        return classpathLocation(path, parent);
    }

    /**
     * The location Core names a file import with, a relative one resolved against the directory of the declaring
     * source.
     */
    private static @Nullable String fileLocation(ConnectionString declaration, String path, @Nullable String parent) {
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

    /**
     * The location Core names a relative classpath import with, resolved against the directory of a declaring
     * classpath source.
     */
    private static String classpathLocation(String path, @Nullable String parent) {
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

    /**
     * An import of another provider a source declares.
     *
     * @param provider         The provider of the import
     * @param connectionString The declaration, unless the import is structured
     * @param fields           The fields of a structured declaration
     */
    private record RemoteImport(String provider, @Nullable ConnectionString connectionString, @Nullable Map<String, Object> fields) {

        boolean isImportOf(Trace trace) {
            if (!provider.equalsIgnoreCase(trace.provider())) {
                return false;
            }
            ConnectionString declared = trace.context().connectionString();
            if (declared != null) {
                return connectionString != null && scalarIdentityOf(declared).equals(scalarIdentityOf(connectionString));
            }
            return fields != null && trace.structured().test(fields);
        }
    }

    /**
     * The trace of the imports that lead to the declaration of an import.
     *
     * @param context    The import context
     * @param provider   The provider of the import
     * @param structured Whether the fields of a structured declaration declare the import
     * @param parent     The location of the source that declares the import
     * @param occurrence The times Core resolved the declaration before
     * @param progress   How far the trace has followed the resolutions of the declaration
     */
    private record Trace(PropertySourceImporter.ImportContext<?> context, String provider, Predicate<Map<String, Object>> structured,
                         @Nullable String parent, Occurrence occurrence, Progress progress) {

        Trace(PropertySourceImporter.ImportContext<?> context, String provider, Predicate<Map<String, Object>> structured,
              @Nullable String parent, Occurrence occurrence) {
            this(context, provider, structured, parent, occurrence, new Progress());
        }

        void nextRoot() {
            progress.importedForRoot = false;
        }

        /**
         * As Core does, a declaration is resolved again for a source until it imports a property source.
         *
         * @return Whether the declaration reached is the one Core is resolving
         */
        boolean matched() {
            if (progress.importedForRoot) {
                return false;
            }
            List<Boolean> previous = occurrence.previous();
            int index = progress.matches++;
            if (index == previous.size()) {
                return true;
            }
            if (index < previous.size() && Boolean.TRUE.equals(previous.get(index))) {
                progress.importedForRoot = true;
            }
            return false;
        }
    }

    /**
     * How far a trace has followed the resolutions of a declaration.
     */
    private static final class Progress {

        /**
         * The number of times the trace reached the declaration where Core resolves it.
         */
        private int matches;

        /**
         * Whether the declaration imported a property source for the source traced.
         */
        private boolean importedForRoot;
    }

    /**
     * Records the times Core resolves each declaration in a load, and whether each imported a property source, so
     * that a declaration resolved several times is traced to the resolution Core is making. An importer keeps one for
     * the load it belongs to.
     */
    public static final class Occurrences {

        private final Map<Object, Slot> byDeclaration = new IdentityHashMap<>();
        private final Map<List<Object>, List<Boolean>> outcomes = new HashMap<>();
        private final Map<Object, Map<String, String>> structuredFields = new IdentityHashMap<>();

        /**
         * Records the fields of a structured declaration, which identify it as Core does.
         *
         * @param declaration The declaration an importer created
         * @param values      The fields of the declaration, as Core passed them
         */
        public synchronized void declared(Object declaration, ConvertibleValues<?> values) {
            structuredFields.put(declaration, identityOf(values.asMap()));
        }

        /**
         * @param context The import context
         * @return The fields that identify a structured declaration, or {@code null} for a scalar one
         */
        synchronized @Nullable Map<String, String> fieldsOf(PropertySourceImporter.ImportContext<?> context) {
            return structuredFields.get(context.importDeclaration());
        }

        /**
         * @param context The import context
         * @return The times Core resolved the declaration of the import before, from the same location. The retries of
         * an import share its declaration, and so its occurrence.
         */
        synchronized Occurrence of(PropertySourceImporter.ImportContext<?> context) {
            Slot slot = byDeclaration.computeIfAbsent(context.importDeclaration(), declaration -> {
                PropertySource.Origin parent = context.parentOrigin();
                // as Core does, a scalar declaration is identified by its location and a structured one by its fields
                ConnectionString connectionString = context.connectionString();
                Object key = connectionString != null ? scalarIdentityOf(connectionString) : structuredFields.get(declaration);
                List<Object> located = Arrays.asList(parent == null ? null : parent.location(), key);
                List<Boolean> resolved = outcomes.computeIfAbsent(located, k -> new ArrayList<>());
                resolved.add(false);
                return new Slot(resolved, resolved.size() - 1);
            });
            return new Occurrence(List.copyOf(slot.outcomes().subList(0, slot.index())));
        }

        /**
         * @param context  The import context
         * @param imported Whether the import returned a property source
         */
        public synchronized void imported(PropertySourceImporter.ImportContext<?> context, boolean imported) {
            Slot slot = byDeclaration.get(context.importDeclaration());
            if (slot != null) {
                slot.outcomes().set(slot.index(), imported);
            }
        }

        private record Slot(List<Boolean> outcomes, int index) {
        }
    }

    /**
     * The times Core resolved the declaration of an import before in a load.
     *
     * @param previous Whether each of them returned a property source, in their order
     */
    public record Occurrence(List<Boolean> previous) {
    }
}
