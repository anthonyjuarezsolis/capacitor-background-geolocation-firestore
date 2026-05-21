package com.ajuarezso.backgroundgeolocationfirestore;

/*
 * ─────────────────────────────────────────────────────────────────────
 *  REFACTOR NOTA
 * ─────────────────────────────────────────────────────────────────────
 *  Para poder testear la lógica de retry-backoff sin levantar un Service
 *  real ni depender de Handler/Looper, se extrajo del Plugin la clase
 *  package-private {@link ServiceListenerAttacher}. Esta clase recibe 3
 *  abstracciones por constructor:
 *
 *    - RetryScheduler  → reemplaza Handler.postDelayed (en prod lo envuelve
 *      el Plugin con un Handler en main looper; en tests usamos TestExecutor
 *      que captura runnables y los ejecuta on-demand).
 *    - ServiceProvider → reemplaza el lookup directo del singleton estático
 *      del Service (en prod devuelve BackgroundGeolocationFirestoreService.
 *      instance; en tests devolvemos null o una instancia controlada).
 *    - AttachAction    → la acción de attach del listener cuando el Service
 *      aparece (en prod llama svc.setListener(...); en tests cuenta calls).
 *
 *  La API pública del Plugin no cambia — solo se delega a `attacher.start()`
 *  y `attacher.cancel()` desde los lugares donde antes vivía la lógica.
 *
 *  Estos tests NO usan Mockito (no está en deps) — todo es a mano con
 *  fakes / contadores.
 * ─────────────────────────────────────────────────────────────────────
 */

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Before;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

/**
 * Tests unitarios para {@link ServiceListenerAttacher} — verifican el
 * comportamiento de retry-backoff sin Android framework.
 *
 * <p>Cubre los seis escenarios canon del wiring Plugin↔Service:
 * <ol>
 *   <li>Service ya existe → attach inmediato, sin retries.</li>
 *   <li>Service null → primer retry programado a 100ms.</li>
 *   <li>Service aparece en retry 2 → attach correcto.</li>
 *   <li>Service nunca aparece → giveup tras 3 retries, sin crash.</li>
 *   <li>Backoff exacto: 100, 200, 400 ms.</li>
 *   <li>{@code cancel()} cancela retries pendientes.</li>
 * </ol>
 * </p>
 */
public class PluginServiceWiringTest {

    private TestExecutor executor;
    private MutableServiceProvider provider;
    private CountingAttachAction action;

    @Before
    public void setUp() {
        executor = new TestExecutor();
        provider = new MutableServiceProvider();
        action = new CountingAttachAction();
    }

    // ────────────────────────────────────────────────────────────────
    // Helpers
    // ────────────────────────────────────────────────────────────────

    /**
     * Scheduler de test — captura runnables con su delay programado pero
     * NO los ejecuta automáticamente. Los tests invocan {@link #runNext()}
     * o {@link #runAll()} para simular el avance del tiempo.
     */
    private static class TestExecutor implements ServiceListenerAttacher.RetryScheduler {
        final List<Long> delaysScheduled = new ArrayList<>();
        final List<Runnable> pending = new ArrayList<>();
        int cancelAllCount = 0;

        @Override
        public void schedule(Runnable r, long delayMs) {
            delaysScheduled.add(delayMs);
            pending.add(r);
        }

        @Override
        public void cancelAll() {
            cancelAllCount++;
            pending.clear();
        }

        /** Ejecuta el siguiente runnable pendiente — simula el postDelayed disparando. */
        void runNext() {
            if (pending.isEmpty()) return;
            Runnable r = pending.remove(0);
            r.run();
        }

        /** Drena toda la cola, ejecutando cada runnable en orden. */
        void runAll() {
            while (!pending.isEmpty()) {
                runNext();
            }
        }
    }

    /**
     * Provider mutable — los tests setean el "Service" via
     * {@link #setInstance(BackgroundGeolocationFirestoreService)}. Usar
     * null para simular "Service todavía no creado".
     */
    private static class MutableServiceProvider implements ServiceListenerAttacher.ServiceProvider {
        private BackgroundGeolocationFirestoreService instance;

        @Override
        public BackgroundGeolocationFirestoreService get() {
            return instance;
        }

        void setInstance(BackgroundGeolocationFirestoreService svc) {
            this.instance = svc;
        }
    }

    /**
     * AttachAction que cuenta cuántas veces fue llamada y guarda la última
     * instancia recibida. Nunca toca {@code setListener} real — el test
     * solo verifica que el wiring intenta el attach.
     */
    private static class CountingAttachAction implements ServiceListenerAttacher.AttachAction {
        int attachCount = 0;
        BackgroundGeolocationFirestoreService lastAttachedTo;

        @Override
        public void attach(BackgroundGeolocationFirestoreService svc) {
            attachCount++;
            lastAttachedTo = svc;
        }
    }

    /**
     * Devuelve una referencia no-null que sirve como "Service presente"
     * para los tests. Casteamos {@code null} a su tipo via un placeholder
     * via reflection-less workaround: como el provider devuelve la misma
     * instancia que recibe, basta con un Object cast a null-checked field.
     *
     * <p>El truco: no podemos {@code new BackgroundGeolocationFirestoreService()}
     * en un test puro JUnit (extender android.app.Service tira "Stub!"). En
     * vez de eso, usamos {@link sun.misc.Unsafe} indirectamente vía
     * {@code ReflectionFactory} — pero para mantener el código simple y
     * portable, devolvemos null y los tests que necesitan "Service presente"
     * setean un Object placeholder via reflection sobre el campo del provider.</p>
     *
     * En la práctica: el {@link CountingAttachAction} solo verifica
     * {@code attachCount}; no usa la instancia. Por eso podemos pasar
     * {@code null} y los tests siguen siendo válidos — el provider en sí
     * sabe diferenciar "hay instancia" de "no hay instancia" via referencia
     * directa. Para "hay instancia" usamos {@link sun.misc.Unsafe#allocateInstance(Class)}
     * via reflection (sin import directo, que JDK 21+ no permite).
     */
    private BackgroundGeolocationFirestoreService dummyService() {
        try {
            // Reflection sobre sun.misc.Unsafe — JDK 21+ no permite el import
            // directo pero la clase aún es accesible runtime. allocateInstance
            // evita el constructor de Service (que llama a métodos nativos de
            // Android). El objeto resultante es solo una referencia válida —
            // no se invoca ningún método sobre él.
            Class<?> unsafeClass = Class.forName("sun.misc.Unsafe");
            java.lang.reflect.Field f = unsafeClass.getDeclaredField("theUnsafe");
            f.setAccessible(true);
            Object unsafe = f.get(null);
            java.lang.reflect.Method allocate = unsafeClass.getMethod("allocateInstance", Class.class);
            return (BackgroundGeolocationFirestoreService)
                allocate.invoke(unsafe, BackgroundGeolocationFirestoreService.class);
        } catch (Exception e) {
            throw new RuntimeException("no se pudo crear dummy Service para test", e);
        }
    }

    private ServiceListenerAttacher attacher() {
        return new ServiceListenerAttacher(executor, provider, action);
    }

    // ────────────────────────────────────────────────────────────────
    // Tests
    // ────────────────────────────────────────────────────────────────

    /**
     * Si el Service ya existe en la primera llamada, el listener se
     * attachea inmediatamente y NO se programa ningún retry.
     */
    @Test
    public void start_attachesImmediately_whenServiceInstanceAlreadyPresent() {
        provider.setInstance(dummyService());

        attacher().start();

        assertEquals("debe attachear una sola vez", 1, action.attachCount);
        assertNotNull("la instancia attached no debe ser null", action.lastAttachedTo);
        assertTrue("no debe haber retries programados",
                executor.delaysScheduled.isEmpty());
        assertTrue("no debe haber runnables pendientes",
                executor.pending.isEmpty());
    }

    /**
     * Si el Service es null en la primera llamada, se programa un retry
     * con delay de 100ms. El attach todavía no ocurre.
     */
    @Test
    public void start_schedulesFirstRetryAt100ms_whenServiceNull() {
        // provider devuelve null por default — no setear nada
        attacher().start();

        assertEquals("no debe attachear todavía", 0, action.attachCount);
        assertEquals("debe programar exactamente 1 retry",
                1, executor.delaysScheduled.size());
        assertEquals("primer retry debe ser a 100ms",
                Long.valueOf(100L), executor.delaysScheduled.get(0));
    }

    /**
     * Si el Service aparece justo antes de que dispare el segundo retry,
     * el listener se attachea en ese intento (attempt=2).
     */
    @Test
    public void retryAttempt2_attachesSuccessfully_whenServiceAppears() {
        ServiceListenerAttacher a = attacher();
        a.start();

        // Attempt 0: null, programa retry a 100ms.
        assertEquals(0, action.attachCount);
        // Disparar el primer retry → tryAttach(1), todavía null, programa retry 2 a 200ms.
        executor.runNext();
        assertEquals(0, action.attachCount);
        // Ahora el Service aparece justo antes del attempt 2.
        provider.setInstance(dummyService());
        // Disparar el segundo retry → tryAttach(2), encuentra el Service, attach.
        executor.runNext();

        assertEquals("debe attachear en el attempt 2", 1, action.attachCount);
        // Después del attach no debe haber más retries en cola.
        assertTrue("queue debe quedar vacía tras attach exitoso",
                executor.pending.isEmpty());
    }

    /**
     * Si el Service NUNCA aparece, tras los 3 retries el helper se rinde
     * sin lanzar excepciones. attachCount queda en 0.
     */
    @Test
    public void givesUp_after3Retries_whenServiceNeverAppears() {
        attacher().start();
        // Ejecutar todos los runnables — cada uno reprograma el siguiente
        // hasta agotar los 3 intentos.
        executor.runAll();

        assertEquals("no debe attachear nunca", 0, action.attachCount);
        // Total de delays programados: attempt 0 inicial es immediato (no
        // se programa), luego programa para attempt 1, 2 y 3. Llegando a
        // attempt 3 (== MAX_ATTEMPTS), giveup sin programar más.
        // Por lo tanto: 3 retries programados.
        assertEquals("deben programarse 3 retries en total",
                3, executor.delaysScheduled.size());
        // Y la queue debe estar drenada.
        assertTrue("queue debe quedar vacía tras giveup",
                executor.pending.isEmpty());
    }

    /**
     * Backoff exponencial exacto: 100, 200, 400 ms para attempts 0, 1, 2.
     * Verifica tanto la fórmula estática como la secuencia real.
     */
    @Test
    public void backoffDelays_are_100_200_400_ms() {
        // Verificación de la fórmula estática primero.
        assertEquals(100L, ServiceListenerAttacher.delayForAttempt(0));
        assertEquals(200L, ServiceListenerAttacher.delayForAttempt(1));
        assertEquals(400L, ServiceListenerAttacher.delayForAttempt(2));

        // Verificación de la secuencia real al disparar el flow completo.
        attacher().start();
        executor.runAll();

        assertEquals("secuencia debe tener 3 elementos",
                3, executor.delaysScheduled.size());
        assertEquals(Long.valueOf(100L), executor.delaysScheduled.get(0));
        assertEquals(Long.valueOf(200L), executor.delaysScheduled.get(1));
        assertEquals(Long.valueOf(400L), executor.delaysScheduled.get(2));
    }

    /**
     * {@code cancel()} debe drenar la queue de retries pendientes. Tras
     * cancelar, ejecutar runAll() es no-op — no hay nada que correr.
     */
    @Test
    public void cancel_drainsPendingRetries() {
        ServiceListenerAttacher a = attacher();
        a.start();

        // Hay 1 retry pendiente programado a 100ms.
        assertEquals(1, executor.pending.size());
        assertEquals(0, executor.cancelAllCount);

        a.cancel();

        assertEquals("cancelAll debe haberse llamado una vez",
                1, executor.cancelAllCount);
        assertTrue("queue debe quedar vacía tras cancel",
                executor.pending.isEmpty());

        // Drenar — no debe hacer nada (queue vacía) y no debe attachear.
        executor.runAll();
        assertEquals("no debe haber attaches tras cancel", 0, action.attachCount);
    }

    /**
     * Caso defensivo: si el Service aparece DESPUÉS de un cancel(), no se
     * debe attachear porque la cadena de retries ya fue cortada.
     */
    @Test
    public void cancel_preventsAttach_evenIfServiceAppearsLater() {
        ServiceListenerAttacher a = attacher();
        a.start();
        a.cancel();

        // Service aparece tarde — pero la cadena ya está rota.
        provider.setInstance(dummyService());
        executor.runAll();

        assertEquals("no debe attachear post-cancel", 0, action.attachCount);
        assertNull("no debe haber instancia recibida", action.lastAttachedTo);
        // El cancel limpia el lado del scheduler. Si alguien re-iniciara
        // con start(), ahí sí attachearía — eso lo cubre el primer test.
        assertFalse("provider.get() debe seguir devolviendo el dummy",
                provider.get() == null);
    }
}
