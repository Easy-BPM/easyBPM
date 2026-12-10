package com.example.actionpack;

import com.easy.bpm.extensions.sdk.ActionExecutionContext;
import com.easy.bpm.extensions.sdk.ActionExecutor;
import java.util.LinkedHashMap;
import java.util.Map;

/** Implement your integration here. Keep secrets out of results, logs and exception messages. */
public final class Action implements ActionExecutor {
    public Map<String, Object> execute(ActionExecutionContext context, Map<String, ?> configuration, Map<String, ?> inputs) {
        // Use context.getInvocationId() as an external idempotency key for side effects.
        Map<String, Object> output = new LinkedHashMap<>();
        output.put("result", inputs.get("payload"));
        return output;
    }
}
