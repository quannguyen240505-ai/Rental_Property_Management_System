package com.rental.ai.util;

import tools.jackson.core.StreamReadConstraints;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

public final class RoomJson {
    // Room search accepts 1,000 UUIDs and room sync accepts the full bounded Property snapshot.
    // These limits are separate from the public chatbot parser.
    public static final JsonMapper MAPPER = JsonMapper.builder(JsonFactory.builder().streamReadConstraints(
                    StreamReadConstraints.builder().maxDocumentLength(8L * 1024 * 1024)
                            .maxStringLength(8192).maxNestingDepth(12).build()).build())
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS, DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
            .build();

    private RoomJson() {}
}
