package com.easy.bpm.extensions.sdk;

import java.util.List;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Compiled independently of Spring/backend: documents the public Java construction contract. */
class JavaConsumerTest {
    @Test void developerCanConstructAndValidateAnExtension() {
        FieldDescriptor input = new FieldDescriptor("customer-id", "Customer ID", "string", true);
        ActionDescriptor action = new ActionDescriptor("lookup", "Lookup", null, "http", List.of(), List.of(input), List.of());
        ExtensionDescriptor extension = new ExtensionDescriptor(1, "org.example.crm", "1.0.0", "CRM", null, List.of(action));
        assertTrue(ExtensionValidator.validate(extension).isEmpty());
    }
}
