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
import io.micronaut.context.env.PropertySource;
import io.micronaut.context.env.PropertySourceImporter;
import io.micronaut.core.annotation.Internal;
import io.micronaut.core.io.file.FileSystemResourceLoader;
import io.micronaut.core.io.scan.ClassPathResourceLoader;
import io.micronaut.core.order.OrderUtil;
import org.jspecify.annotations.Nullable;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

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
    private static final String OPTIONAL_PREFIX = "optional:";
    // bounds the files read again to find the configuration that imports a file
    private static final int MAX_TRACED_IMPORTS = 64;

    private RemoteConfigImportSources() {
    }

    /**
     * @param context The import context
     * @return The property sources of the environment, and the file that declares the import when it is itself
     * imported, in their order of precedence
     */
    public static List<PropertySource> of(PropertySourceImporter.ImportContext<?> context) {
        List<PropertySource> sources = new ArrayList<>(context.environment().getPropertySources());
        declaringSource(context, sources).ifPresent(declaring -> sources.add(atImportTier(context, declaring, sources)));
        // stable: a file read again at the tier of a source comes after it, so it overrides it, as imports do
        OrderUtil.sortOrdered(sources);
        return sources;
    }

    /**
     * The file that declares this import when it is itself imported, rather than one of the property sources of the
     * environment, read again from its location. Imports from other providers are not read again.
     */
    private static Optional<PropertySource> declaringSource(PropertySourceImporter.ImportContext<?> context, List<PropertySource> sources) {
        PropertySource.Origin origin = context.parentOrigin();
        String location = origin == null ? null : origin.location();
        if (location == null || sources.stream().anyMatch(source -> location.equals(source.getOrigin().location()))) {
            return Optional.empty();
        }
        return readImportedFile(context, location);
    }

    /**
     * Reads a file or classpath resource imported by a configuration again.
     */
    private static Optional<PropertySource> readImportedFile(PropertySourceImporter.ImportContext<?> context, String location) {
        PropertySource.Origin origin = PropertySource.Origin.of(location);
        if (location.startsWith(FileSystemResourceLoader.PREFIX)) {
            return context.importPropertySource(FileSystemResourceLoader.defaultLoader(),
                location.substring(FileSystemResourceLoader.PREFIX.length()), location, origin);
        }
        if (location.startsWith(ClassPathResourceLoader.PREFIX)) {
            return context.importClasspathPropertySource(location.substring(ClassPathResourceLoader.PREFIX.length()),
                location, origin, false);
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
    private static PropertySource atImportTier(PropertySourceImporter.ImportContext<?> context, PropertySource declaring, List<PropertySource> sources) {
        String location = declaring.getOrigin().location();
        int tier = sources.stream()
            .filter(source -> importsLeadTo(context, source, location))
            .mapToInt(PropertySource::getOrder)
            .max()
            .orElseGet(() -> sources.stream()
                .filter(source -> !importLocations(source).isEmpty())
                .mapToInt(PropertySource::getOrder)
                .min()
                .orElse(AbstractPropertySourceLoader.DEFAULT_POSITION));
        Map<String, Object> values = new LinkedHashMap<>();
        declaring.forEach(key -> values.put(key, declaring.get(key)));
        return PropertySource.of(declaring.getName(), values, declaring.getOrigin(), tier);
    }

    /**
     * Whether the file and classpath imports of the given source, or of the files it imports, import the location.
     */
    private static boolean importsLeadTo(PropertySourceImporter.ImportContext<?> context, PropertySource root, String location) {
        Set<String> visited = new HashSet<>();
        Deque<String> pending = new ArrayDeque<>(importLocations(root));
        while (!pending.isEmpty() && visited.size() < MAX_TRACED_IMPORTS) {
            String imported = pending.removeFirst();
            if (imported.equals(location)) {
                return true;
            }
            if (visited.add(imported)) {
                readImportedFile(context, imported).ifPresent(source -> pending.addAll(importLocations(source)));
            }
        }
        return false;
    }

    /**
     * The locations of the file and classpath imports a source declares, as the origins of the imported files name
     * them.
     */
    private static List<String> importLocations(PropertySource source) {
        List<String> locations = new ArrayList<>();
        for (String key : source) {
            if (key.equals(CONFIG_IMPORT) || key.startsWith(CONFIG_IMPORT + '.') || key.startsWith(CONFIG_IMPORT + '[')) {
                Object value = source.get(key);
                if (value instanceof Iterable<?> values) {
                    values.forEach(v -> importLocation(v).ifPresent(locations::add));
                } else {
                    importLocation(value).ifPresent(locations::add);
                }
            }
        }
        return locations;
    }

    private static Optional<String> importLocation(@Nullable Object value) {
        if (value == null) {
            return Optional.empty();
        }
        String declaration = value.toString().trim();
        if (declaration.startsWith(OPTIONAL_PREFIX)) {
            declaration = declaration.substring(OPTIONAL_PREFIX.length());
        }
        for (String prefix : List.of(FileSystemResourceLoader.PREFIX, ClassPathResourceLoader.PREFIX)) {
            if (declaration.startsWith(prefix)) {
                String path = declaration.substring(prefix.length());
                if (path.startsWith("//")) {
                    path = path.substring(2);
                }
                return Optional.of(prefix + path);
            }
        }
        return Optional.empty();
    }
}
