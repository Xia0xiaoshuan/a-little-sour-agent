package life.spf.agent;

import java.util.function.Supplier;

/** The model selected for this turn follows tool calls onto their worker threads. */
public final class ExecutionModel {
    private static final InheritableThreadLocal<String> ACTIVE = new InheritableThreadLocal<>();

    public static String current(String fallback) {
        String active = ACTIVE.get();
        return active == null ? fallback : active;
    }

    static <T> T with(String model, Supplier<T> work) {
        String previous = ACTIVE.get();
        ACTIVE.set(model);
        try {
            return work.get();
        } finally {
            if (previous == null) ACTIVE.remove();
            else ACTIVE.set(previous);
        }
    }
}
