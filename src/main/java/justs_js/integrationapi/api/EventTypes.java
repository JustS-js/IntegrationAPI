package justs_js.integrationapi.api;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

public abstract class EventTypes<E> {
    // Insertion order is kept (subscriptions go out in a stable order), reads are thread-safe.
    private final Map<String, Class<? extends E>> typeToClassMap = Collections.synchronizedMap(new LinkedHashMap<>());
    private final Map<Class<? extends E>, String> classToTypeMap = new ConcurrentHashMap<>();

    public Class<? extends E> register(String type, Class<? extends E> eventClass) {
        typeToClassMap.put(type, eventClass);
        classToTypeMap.put(eventClass, type);
        return eventClass;
    }

    public Class<? extends E> get(String type) {
        return typeToClassMap.get(type);
    }

    public String getType(Class<? extends E> eventClass) {
        return classToTypeMap.get(eventClass);
    }

    public Collection<Class<? extends E>> getRegisteredClasses() {
        synchronized (typeToClassMap) {
            return List.copyOf(typeToClassMap.values());
        }
    }

    public Set<String> getRegisteredTypes() {
        synchronized (typeToClassMap) {
            return Collections.unmodifiableSet(new LinkedHashSet<>(typeToClassMap.keySet()));
        }
    }
}
