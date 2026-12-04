package app.proxma.uptcl;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Calls the app's Kotlin suspend functions and collects its Flows from plain Java, by reflection.
 * Every kotlin / kotlinx name used here was checked against the UPTCL 11.0.41 dex (not renamed by R8):
 * kotlin.coroutines.Continuation{getContext,resumeWith}, kotlin.coroutines.EmptyCoroutineContext.INSTANCE,
 * kotlin.coroutines.intrinsics.CoroutineSingletons.COROUTINE_SUSPENDED, kotlin.Result$Failure.exception,
 * kotlin.Unit.INSTANCE, kotlinx.coroutines.flow.Flow.collect, kotlinx.coroutines.flow.FlowCollector.emit.
 *
 * The continuation carries EmptyCoroutineContext (no dispatcher, no Job): the app's channelFlow then
 * runs its producer on Dispatchers.Default and resumes us on whatever thread finishes, while the
 * caller just blocks on a latch.
 */
final class Suspend {

    private Suspend() {}

    private static Class<?> continuationClass() throws ClassNotFoundException {
        return Class.forName("kotlin.coroutines.Continuation");
    }

    private static Object coroutineSuspended() throws Exception {
        return Class.forName("kotlin.coroutines.intrinsics.CoroutineSingletons")
            .getField("COROUTINE_SUSPENDED").get(null);
    }

    /** A continuation that hands its result to {@code box} and releases {@code done}. */
    private static Object continuation(final AtomicReference<Object> box, final CountDownLatch done)
            throws Exception {
        Class<?> contClass = continuationClass();
        final Object context = Class.forName("kotlin.coroutines.EmptyCoroutineContext")
            .getField("INSTANCE").get(null);
        InvocationHandler handler = (proxy, method, args) -> {
            switch (method.getName()) {
                case "getContext":
                    return context;
                case "resumeWith":
                    box.set(args[0]);
                    done.countDown();
                    return null;
                case "hashCode":
                    return System.identityHashCode(proxy);
                case "equals":
                    return proxy == args[0];
                case "toString":
                    return "ProxmaUptclContinuation";
                default:
                    return null;
            }
        };
        return Proxy.newProxyInstance(contClass.getClassLoader(), new Class<?>[]{contClass}, handler);
    }

    /**
     * Invokes a suspend method (its trailing Continuation parameter is supplied here) and waits for
     * the value, whether it returns directly or suspends and resumes later.
     */
    static Object call(Method method, Object target, Object[] args, long timeoutMs) throws Exception {
        AtomicReference<Object> box = new AtomicReference<>();
        CountDownLatch done = new CountDownLatch(1);
        Object[] full = Arrays.copyOf(args, args.length + 1);
        full[args.length] = continuation(box, done);
        Object result = invoke(method, target, full);
        if (result == coroutineSuspended()) {
            if (!done.await(timeoutMs, TimeUnit.MILLISECONDS)) {
                throw new TimeoutException(method.getName() + " did not resume in " + timeoutMs + " ms");
            }
            result = box.get();
        }
        return unwrapResult(result);
    }

    /**
     * Collects {@code flow} until it emits an item whose class name starts with {@code terminalPrefix}
     * (the app's BaseResult$Success / BaseResult$Error) or completes, and returns that item (null when
     * the flow completed without one). The collector never suspends.
     */
    static Object firstResult(Object flow, final String terminalPrefix, long timeoutMs) throws Exception {
        Class<?> flowClass = Class.forName("kotlinx.coroutines.flow.Flow");
        Class<?> collectorClass = Class.forName("kotlinx.coroutines.flow.FlowCollector");
        final Object unit = Class.forName("kotlin.Unit").getField("INSTANCE").get(null);

        final AtomicReference<Object> terminal = new AtomicReference<>();
        final CountDownLatch done = new CountDownLatch(1);
        InvocationHandler emitHandler = (proxy, method, args) -> {
            switch (method.getName()) {
                case "emit":
                    Object value = args[0];
                    if (value != null && value.getClass().getName().startsWith(terminalPrefix)
                            && terminal.compareAndSet(null, value)) {
                        done.countDown();
                    }
                    return unit;
                case "hashCode":
                    return System.identityHashCode(proxy);
                case "equals":
                    return proxy == args[0];
                case "toString":
                    return "ProxmaUptclCollector";
                default:
                    return null;
            }
        };
        Object collector = Proxy.newProxyInstance(collectorClass.getClassLoader(),
            new Class<?>[]{collectorClass}, emitHandler);

        AtomicReference<Object> completion = new AtomicReference<>();
        Object cont = continuation(completion, done);
        Method collect = flowClass.getMethod("collect", collectorClass, continuationClass());
        Object direct = invoke(collect, flow, new Object[]{collector, cont});
        if (direct != coroutineSuspended()) {
            completion.set(direct);
            done.countDown();
        }
        if (!done.await(timeoutMs, TimeUnit.MILLISECONDS)) {
            throw new TimeoutException("flow produced no result in " + timeoutMs + " ms");
        }
        Object result = terminal.get();
        if (result != null) return result;
        unwrapResult(completion.get()); // completed: rethrow its failure, if any
        return null;
    }

    private static Object invoke(Method method, Object target, Object[] args) throws Exception {
        try {
            return method.invoke(target, args);
        } catch (InvocationTargetException e) {
            Throwable cause = e.getCause();
            if (cause instanceof Exception) throw (Exception) cause;
            if (cause instanceof Error) throw (Error) cause;
            throw e;
        }
    }

    /** A resumed value is either the value itself or a kotlin.Result$Failure holding the exception. */
    private static Object unwrapResult(Object result) throws Exception {
        if (result != null && "kotlin.Result$Failure".equals(result.getClass().getName())) {
            Object t = result.getClass().getField("exception").get(result);
            if (t instanceof Exception) throw (Exception) t;
            if (t instanceof Error) throw (Error) t;
            throw new IllegalStateException(String.valueOf(t));
        }
        return result;
    }
}
