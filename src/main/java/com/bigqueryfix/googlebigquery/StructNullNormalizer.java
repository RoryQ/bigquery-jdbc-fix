package com.bigqueryfix.googlebigquery;

import com.bigqueryfix.googlebigquery.StructSchema.ArrayNode;
import com.bigqueryfix.googlebigquery.StructSchema.Node;
import com.bigqueryfix.googlebigquery.StructSchema.PrimitiveNode;
import com.bigqueryfix.googlebigquery.StructSchema.StructNode;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Normalizes Simba's BigQuery STRUCT/ARRAY JSON payloads so JetBrains' BigQueryGridColumnsManager
 * never shifts flattened sub-columns when nested STRUCTs are NULL or nested ARRAYs are empty/NULL.
 *
 * Root cause in IntelliJ/DataGrip (DBE-17806, DBE-23219, DBE-24462):
 *   - BQStructNode.set() returns Pair(0, 0) when a nested struct value is null (not a Map with "f").
 *   - BQArrayNode.set() returns Pair(0, 0) when a nested array value is null or empty [].
 *   - The parent BQStructNode increments columnCount by the child's returned columnCount (0),
 *     causing all subsequent sibling fields to shift left into the wrong columns.
 *
 * By expanding null nested STRUCTs into schema-shaped {"f":[{"v":null},...]} skeletons and padding
 * empty/null nested ARRAYs inside STRUCTs with a single null-skeleton element, every child node
 * writes explicit nulls to its own sub-columns and advances columnCount by its exact column width.
 */
final class StructNullNormalizer {

    private StructNullNormalizer() {
    }

    static String normalize(String rawJson, Node columnSchema) {
        if (rawJson == null || columnSchema == null) {
            return rawJson;
        }
        try {
            Object parsed = parseWithSimbaFallback(rawJson);
            if (!(parsed instanceof Map)) {
                return rawJson;
            }
            Map<?, ?> rootMap = (Map<?, ?>) parsed;
            if (!rootMap.containsKey("v")) {
                return rawJson;
            }
            Object normalizedValue = normalizeNode(rootMap.get("v"), columnSchema, false);
            Map<String, Object> outRoot = new LinkedHashMap<>(2);
            outRoot.put("v", normalizedValue);
            return MiniJson.stringify(outRoot);
        } catch (Throwable ignored) {
            // Defensive fallback: never break a query on unexpected wire formats.
            return rawJson;
        }
    }

    private static Object parseWithSimbaFallback(String rawJson) {
        try {
            return MiniJson.parse(rawJson);
        } catch (RuntimeException firstFailure) {
            // Mirrors BigQueryGridColumnsManager's workaround for Simba emitting malformed {"v":]}
            if (rawJson.contains("{\"v\":]}")) {
                return MiniJson.parse(rawJson.replace("{\"v\":]}", "{\"v\":[]}"));
            }
            throw firstFailure;
        }
    }

    private static Object normalizeNode(Object value, Node schema, boolean insideStruct) {
        if (schema instanceof PrimitiveNode) {
            return value;
        }
        if (schema instanceof StructNode) {
            return normalizeStruct(value, (StructNode) schema);
        }
        if (schema instanceof ArrayNode) {
            return normalizeArray(value, (ArrayNode) schema, insideStruct);
        }
        return value;
    }

    private static Map<String, Object> normalizeStruct(Object value, StructNode structSchema) {
        List<?> rawFields = null;
        if (value instanceof Map) {
            Object f = ((Map<?, ?>) value).get("f");
            if (f instanceof List) {
                rawFields = (List<?>) f;
            }
        }

        List<Node> fieldSchemas = structSchema.fields;
        List<Object> normalizedFields = new ArrayList<>(fieldSchemas.size());
        for (int i = 0; i < fieldSchemas.size(); i++) {
            Object rawFieldVal = null;
            if (rawFields != null && i < rawFields.size()) {
                Object entry = rawFields.get(i);
                if (entry instanceof Map) {
                    rawFieldVal = ((Map<?, ?>) entry).get("v");
                }
            }
            Object normalizedChild = normalizeNode(rawFieldVal, fieldSchemas.get(i), true);
            normalizedFields.add(wrapV(normalizedChild));
        }

        Map<String, Object> structObj = new LinkedHashMap<>(2);
        structObj.put("f", normalizedFields);
        return structObj;
    }

    private static List<Object> normalizeArray(Object value, ArrayNode arraySchema, boolean insideStruct) {
        if (value instanceof List) {
            List<?> rawList = (List<?>) value;
            if (!rawList.isEmpty()) {
                List<Object> normalized = new ArrayList<>(rawList.size());
                for (Object elem : rawList) {
                    Object elemVal = (elem instanceof Map) ? ((Map<?, ?>) elem).get("v") : null;
                    Object normalizedElem = normalizeNode(elemVal, arraySchema.element, insideStruct);
                    normalized.add(wrapV(normalizedElem));
                }
                return normalized;
            }
        }

        // Empty or null array:
        // - Inside a STRUCT, JetBrains' BQArrayNode.set() returns columnCount=0 for empty/null lists,
        //   which shifts all following sibling columns left. Emit one null-skeleton row so every
        //   flattened sub-column gets null and columnCount advances by the array's exact width.
        // - At top level, columnToExpandedColumn already accounts for the full width, so [] stays [].
        if (insideStruct) {
            Object nullElem = normalizeNode(null, arraySchema.element, true);
            return Collections.singletonList(wrapV(nullElem));
        }
        return Collections.emptyList();
    }

    private static Map<String, Object> wrapV(Object v) {
        Map<String, Object> m = new LinkedHashMap<>(2);
        m.put("v", v);
        return m;
    }
}
