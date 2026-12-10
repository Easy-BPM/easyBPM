package com.example.actionpack;

import com.easy.bpm.extensions.sdk.*;
import java.time.Instant;
import java.util.*;

/** No external test dependency: the Gradle test/check/actionPack tasks execute this SDK-contract smoke. */
public final class ActionSmoke {
    public static void main(String[] args) {
        ExtensionPackage installed = ExtensionPackages.discover().get(0);
        ActionExecutionContext context = new ActionExecutionContext() {
            public String getInvocationId() { return "starter-test"; }
            public int getAttempt() { return 1; }
            public Instant getDeadline() { return Instant.now().plusSeconds(30); }
            public String secret(String field) { throw new AssertionError("No secret field declared"); }
        };
        Object payload = Map.of("items", Arrays.asList(0, false, null, Map.of("ok", true)));
        Map<String, Object> inputs = new HashMap<>(); inputs.put("payload", payload);
        Map<String, Object> result = installed.getExecutors().get("execute").execute(context, Map.of(), inputs);
        JsonValues.validate(result);
        if (!Objects.equals(payload, result.get("result"))) throw new AssertionError("Payload JSON was changed");
        inputs.put("payload", null);
        result = installed.getExecutors().get("execute").execute(context, Map.of(), inputs);
        if (!result.containsKey("result") || result.get("result") != null) throw new AssertionError("Null must remain JSON null");
        System.out.println("ACTION_PACK_STARTER_TEST_PASS");
    }
}
