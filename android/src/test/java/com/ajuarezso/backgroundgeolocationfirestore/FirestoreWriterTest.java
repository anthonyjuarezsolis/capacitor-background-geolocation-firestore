package com.ajuarezso.backgroundgeolocationfirestore;

/*
 * ─────────────────────────────────────────────────────────────────────
 *  REFACTOR NOTA
 * ─────────────────────────────────────────────────────────────────────
 *  Para poder testear la lógica de throttle sin inicializar Firebase
 *  (que requiere `google-services.json` + `FirebaseApp.initializeApp`),
 *  se extrajo la decisión de escritura de `maybeWrite(Location)` en un
 *  método package-private llamado `shouldWrite(Location)`. También se
 *  agregaron dos helpers package-private:
 *    - `getLastWrittenLocationForTest()`
 *    - `setLastWrittenLocationForTest(Location)`
 *  para inspeccionar/simular estado interno sin pasar por la llamada
 *  real a Firestore. La API pública (`setContext`, `clearContext`,
 *  `hasContext`, `maybeWrite`) NO cambia — el refactor es interno.
 *
 *  El test usa una subclase `TestLocation` para evitar el método nativo
 *  `Location.distanceTo`, que en el stub jar de Android tira
 *  `RuntimeException("Stub!")` cuando se corre como pure JUnit (sin
 *  Robolectric ni instrumentation).
 * ─────────────────────────────────────────────────────────────────────
 */

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.location.Location;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.lang.reflect.Field;

/**
 * Tests unitarios para {@link FirestoreWriter} — verifican el throttle de
 * distancia y la gestión de contexto sin tocar Firebase. Coordenadas usadas
 * en la zona Andahuaylas / Lima, Perú (~-13.x, -73.x / -12.x, -77.x).
 */
public class FirestoreWriterTest {

    private FirestoreWriter writer;

    @Before
    public void setUp() throws Exception {
        // El singleton se comparte entre tests — limpiar via reflection
        // y dejar instancia fresca por cada test.
        Field instanceField = FirestoreWriter.class.getDeclaredField("instance");
        instanceField.setAccessible(true);
        instanceField.set(null, null);
        writer = FirestoreWriter.getInstance();
    }

    @After
    public void tearDown() throws Exception {
        writer.clearContext();
    }

    // ────────────────────────────────────────────────────────────────
    // Helpers
    // ────────────────────────────────────────────────────────────────

    /**
     * Subclase de {@link Location} que evita la llamada nativa a
     * `distanceTo`. La distancia se establece manualmente en el setUp del
     * test, simulando el resultado del cálculo geodésico.
     */
    private static class TestLocation extends Location {
        private double mockedDistanceTo;

        TestLocation(double lat, double lng) {
            super("test");
            setLatitude(lat);
            setLongitude(lng);
        }

        @Override
        public float distanceTo(Location dest) {
            // `shouldWrite` llama `lastWrittenLocation.distanceTo(newLoc)`
            // — el mock se setea sobre `this` (lastWritten), no sobre el
            // parámetro. Retornamos `this.mockedDistanceTo` directo.
            return (float) this.mockedDistanceTo;
        }

        TestLocation withMockedDistance(double meters) {
            this.mockedDistanceTo = meters;
            return this;
        }
    }

    private TestLocation loc(double lat, double lng) {
        return new TestLocation(lat, lng);
    }

    // ────────────────────────────────────────────────────────────────
    // setContext / clearContext / hasContext
    // ────────────────────────────────────────────────────────────────

    @Test
    public void setContext_marksHasContextTrue() {
        assertFalse("nuevo writer no debería tener contexto", writer.hasContext());
        writer.setContext("drivers/driver-1", "currentLocation", null, 20.0);
        assertTrue("hasContext debe ser true post-setContext", writer.hasContext());
    }

    @Test
    public void setContext_acceptsNullLocationField_andUsesDefault() throws Exception {
        writer.setContext("drivers/driver-1", null, null, 25.0);

        Field f = FirestoreWriter.class.getDeclaredField("locationField");
        f.setAccessible(true);
        assertEquals("currentLocation", f.get(writer));
    }

    @Test
    public void setContext_normalizesNonPositiveThreshold_to20() throws Exception {
        writer.setContext("drivers/driver-1", "loc", null, 0.0);

        Field f = FirestoreWriter.class.getDeclaredField("thresholdMeters");
        f.setAccessible(true);
        assertEquals(20.0, (double) f.get(writer), 0.001);

        writer.setContext("drivers/driver-1", "loc", null, -5.0);
        assertEquals(20.0, (double) f.get(writer), 0.001);
    }

    @Test
    public void clearContext_resetsStateToNull() {
        writer.setContext("drivers/driver-1", null, null, 20.0);
        writer.setLastWrittenLocationForTest(loc(-13.65, -73.37));

        writer.clearContext();

        assertFalse("hasContext debe ser false post-clear", writer.hasContext());
        assertNull("lastWrittenLocation debe ser null", writer.getLastWrittenLocationForTest());
    }

    @Test
    public void hasContext_returnsFalseWhenNeverConfigured() {
        assertFalse(writer.hasContext());
    }

    // ────────────────────────────────────────────────────────────────
    // shouldWrite — lógica de throttle
    // ────────────────────────────────────────────────────────────────

    @Test
    public void shouldWrite_returnsFalseWhenNoContext() {
        // Plaza de Armas de Andahuaylas
        TestLocation here = loc(-13.65, -73.37);
        assertFalse("sin contexto no debe escribir", writer.shouldWrite(here));
    }

    @Test
    public void shouldWrite_returnsTrueOnFirstCallAfterSetContext() {
        writer.setContext("drivers/driver-1", null, null, 20.0);
        // Primer fix de GPS — Andahuaylas
        TestLocation first = loc(-13.6512, -73.3873);
        assertTrue("primera escritura siempre procede", writer.shouldWrite(first));
    }

    @Test
    public void shouldWrite_returnsFalseWhenDistanceBelowThreshold() {
        writer.setContext("drivers/driver-1", null, null, 20.0);
        // Última escritura cerca de la Plaza de Armas — mock 5m de
        // movimiento (debajo del threshold 20m). El writer llama a
        // `lastWrittenLocation.distanceTo(loc)`, así que el mock va en LAST.
        TestLocation last = loc(-13.65, -73.37).withMockedDistance(5.0);
        writer.setLastWrittenLocationForTest(last);

        TestLocation next = loc(-13.6501, -73.3701);
        assertFalse("5m < 20m no debe escribir", writer.shouldWrite(next));
    }

    @Test
    public void shouldWrite_returnsTrueWhenDistanceExceedsThreshold() {
        writer.setContext("drivers/driver-1", null, null, 20.0);
        // Última escritura cerca de la Plaza de Armas
        TestLocation last = loc(-13.65, -73.37).withMockedDistance(35.0);
        writer.setLastWrittenLocationForTest(last);

        // Movimiento simulado de 35m (> threshold 20m)
        TestLocation next = loc(-13.6505, -73.3705);

        assertTrue("35m > 20m debe escribir", writer.shouldWrite(next));
    }

    @Test
    public void shouldWrite_respectsCustomThreshold() {
        // Threshold custom 50m para conductores rápidos
        writer.setContext("drivers/driver-1", null, null, 50.0);
        TestLocation last = loc(-12.0464, -77.0428).withMockedDistance(30.0); // Lima
        writer.setLastWrittenLocationForTest(last);

        TestLocation next = loc(-12.0470, -77.0430);
        // 30m < 50m custom → skip
        assertFalse("30m < 50m custom threshold", writer.shouldWrite(next));

        // Ahora con 60m
        last.withMockedDistance(60.0);
        assertTrue("60m >= 50m custom threshold", writer.shouldWrite(next));
    }

    // ────────────────────────────────────────────────────────────────
    // Estado interno: setContext resetea lastWrittenLocation
    // ────────────────────────────────────────────────────────────────

    @Test
    public void setContext_resetsLastWrittenLocation_soNextWriteAlwaysProceeds() {
        writer.setContext("drivers/driver-1", null, null, 20.0);
        writer.setLastWrittenLocationForTest(loc(-13.65, -73.37));
        assertNotNull(writer.getLastWrittenLocationForTest());

        // Re-llamar setContext (ej. user cambia de turno o re-loguea)
        writer.setContext("drivers/driver-2", null, null, 20.0);

        assertNull("setContext debe limpiar lastWrittenLocation",
                writer.getLastWrittenLocationForTest());

        // Y el primer write subsiguiente procede sin importar la distancia
        TestLocation next = loc(-13.6501, -73.3701);
        assertTrue("primer write tras re-setContext siempre procede",
                writer.shouldWrite(next));
    }

    // ────────────────────────────────────────────────────────────────
    // maybeWrite — paths que NO requieren Firebase
    // ────────────────────────────────────────────────────────────────

    @Test
    public void maybeWrite_returnsNullWhenNoContext() {
        // Sin Firebase inicializado pero también sin contexto — debe cortar
        // ANTES de llegar a la llamada real a Firestore.
        TestLocation here = loc(-13.65, -73.37);
        assertNull("sin contexto debe devolver null", writer.maybeWrite(here));
    }

    @Test
    public void maybeWrite_returnsNullWhenBelowThreshold() {
        writer.setContext("drivers/driver-1", null, null, 20.0);

        TestLocation last = loc(-13.65, -73.37).withMockedDistance(8.0);
        writer.setLastWrittenLocationForTest(last);

        TestLocation next = loc(-13.6501, -73.3701);
        // 8m < 20m → debe cortar antes de tocar Firestore
        assertNull("debajo de threshold debe devolver null", writer.maybeWrite(next));
    }
}
