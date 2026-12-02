package com.easy.bpm.extensions.sdk;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.HashMap;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class JavaRuntimeConsumerTest {
    @SuppressWarnings({"rawtypes", "unchecked"})
    @Test void rawJavaExecutorMapsCannotRegisterNullOrNonExecutorObjects() {
        ExtensionDescriptor descriptor = new ExtensionDescriptor(2, "org.example.java", "1.0.0", "Java package", null,
            List.of(new ActionDescriptor("run", "Run", null, "jvm", List.of(), List.of(), List.of())));
        for (Object invalid : new Object[] { null, "SECRET_CANARY" }) {
            Map raw = new HashMap(); raw.put("run", invalid);
            ExtensionPackageException failure = assertThrows(ExtensionPackageException.class,
                () -> ExtensionPackages.validate(List.of(new ExtensionPackage(1, descriptor, raw))));
            assertEquals("EXECUTOR_MISMATCH", failure.getCode());
            assertFalse(failure.toString().contains("SECRET_CANARY")); assertNull(failure.getCause());
        }
    }
    @Test void javaProviderUsesPublicRuntimeContractsWithoutSpring() {
        ActionExecutionContext context = new ActionExecutionContext() {
            public String getInvocationId() { return "stable-invocation"; }
            public int getAttempt() { return 3; }
            public Instant getDeadline() { return Instant.parse("2026-12-02T12:00:00Z"); }
            public String secret(String fieldId) { return "credential".equals(fieldId) ? "test-secret" : fail("Undeclared secret"); }
        };
        ActionExecutor executor = (execution, configuration, input) -> Map.of("id", execution.getInvocationId(), "amount", input.get("amount"));
        ExtensionDescriptor descriptor = new ExtensionDescriptor(2, "org.example.java", "1.0.0", "Java package", null,
            List.of(new ActionDescriptor("run", "Run", null, "jvm", List.of(), List.of(), List.of())));
        ExtensionPackageProvider provider = () -> List.of(new ExtensionPackage(1, descriptor, Map.of("run", executor)));
        ExtensionPackage installed = ExtensionPackages.validate(provider.packages()).get(0);
        BigDecimal exact = new BigDecimal("0.1000000000000000001");
        Map<String, Object> result = installed.getExecutors().get("run").execute(context, Map.of(), Map.of("amount", exact));
        JsonValues.validate(result);
        assertSame(exact, result.get("amount"));
        assertEquals("stable-invocation", result.get("id"));
        assertEquals(3, context.getAttempt());
        assertEquals("test-secret", context.secret("credential"));
    }
}
