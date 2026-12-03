package com.waenhancer.xposed.features.customization;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import org.junit.Test;

import java.lang.reflect.Method;

public class PropsResolverSelectionTest {

    @SuppressWarnings("unused")
    static final class StaticProps {
        static Object resolve(Object a, StaticProps props, Object c, int id, boolean d) { return null; }
    }

    @SuppressWarnings("unused")
    static final class InstanceProps {
        private Object resolve(Object a, Integer b, Object c, Object d, int id) { return null; }
        private Object unrelated(Object a, int id) { return null; }
    }

    @SuppressWarnings("unused")
    static final class AmbiguousProps {
        private Object first(Object a, Integer b, Object c, Object d, int id) { return null; }
        private Object second(Object a, Integer b, Object c, int id, boolean d) { return null; }
    }

    @Test
    public void picksTheStaticResolver() {
        Method selected = select(StaticProps.class);
        assertEquals("resolve", selected.getName());
    }

    @Test
    public void fallsBackToTheInstanceResolver() {
        Method selected = select(InstanceProps.class);
        assertEquals("resolve", selected.getName());
    }

    @Test
    public void selectsNothingWhenAmbiguous() {
        assertNull(select(AmbiguousProps.class));
    }

    private static Method select(Class<?> type) {
        return PropsOverrideHook.selectResolver(type.getDeclaredMethods(), type);
    }
}
