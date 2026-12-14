package com.modelgateway.upstream;

import tools.jackson.databind.JsonNode;

/** Usage is a billing contract, not a best-effort JSON conversion. */
final class UsageFields {

    private UsageFields() {}

    static int required(JsonNode parent, String field) {
        JsonNode value = parent.path(field);
        if (value.isIntegralNumber()) {
            try {
                int count = Integer.parseInt(value.toString());
                if (count >= 0) {
                    return count;
                }
            } catch (NumberFormatException ignored) {
                // Outside the ledger's integer range.
            }
        }
        throw malformed("invalid usage field: " + field);
    }

    static int optional(JsonNode parent, String field) {
        JsonNode value = parent.path(field);
        return value.isMissingNode() || value.isNull() ? 0 : required(parent, field);
    }

    static UpstreamFailure malformed(String message) {
        return new UpstreamFailure(UpstreamFailure.Kind.MALFORMED_RESPONSE, 200, message);
    }
}
