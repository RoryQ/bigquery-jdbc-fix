package com.bigqueryfix.googlebigquery;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.sql.ResultSetMetaData;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * Extracts the exact nested STRUCT/ARRAY schema tree from Simba's SResultSetMetaData
 * using the same reflection path as JetBrains' BigQueryJdbcHelper so column structures
 * match 1-to-1 with BigQueryGridColumnsManager.
 */
final class StructSchema {

    private StructSchema() {
    }

    sealed interface Node permits StructNode, ArrayNode, PrimitiveNode {
    }

    static final class StructNode implements Node {
        final List<Node> fields;

        StructNode(List<Node> fields) {
            this.fields = Collections.unmodifiableList(fields);
        }
    }

    static final class ArrayNode implements Node {
        final Node element;

        ArrayNode(Node element) {
            this.element = element;
        }
    }

    static final class PrimitiveNode implements Node {
        static final PrimitiveNode INSTANCE = new PrimitiveNode();

        private PrimitiveNode() {
        }
    }

    /**
     * Returns a 1-indexed array of length {@code columnCount + 1}.
     * Entries are non-null only for STRUCT or ARRAY<STRUCT> columns that require normalization.
     */
    static Node[] extractColumns(ResultSetMetaData metaData) {
        if (metaData == null) {
            return null;
        }
        try {
            int columnCount = metaData.getColumnCount();
            if (columnCount <= 0) {
                return null;
            }

            List<?> simbaColMetaList = getSimbaColumnMetadataList(metaData);
            if (simbaColMetaList == null) {
                return null;
            }

            Node[] schemas = null;
            for (int col = 1; col <= columnCount; col++) {
                String typeName = metaData.getColumnTypeName(col);
                if (!"STRUCT".equals(typeName) && !"ARRAY".equals(typeName)) {
                    continue;
                }
                int idx = col - 1;
                if (idx >= simbaColMetaList.size()) {
                    continue;
                }
                List<?> nestedTypes = getNestedTypes(simbaColMetaList.get(idx));
                if (nestedTypes == null || nestedTypes.isEmpty()) {
                    continue;
                }
                List<Node> parsedFields = parseFieldList(nestedTypes);
                if (parsedFields.isEmpty()) {
                    continue;
                }
                StructNode structNode = new StructNode(parsedFields);
                Node rootNode = "ARRAY".equals(typeName) ? new ArrayNode(structNode) : structNode;
                if (schemas == null) {
                    schemas = new Node[columnCount + 1];
                }
                schemas[col] = rootNode;
            }
            return schemas;
        } catch (Throwable ignored) {
            // Never fail query execution due to schema introspection differences.
            return null;
        }
    }

    /**
     * Parses a Simba/BigQuery list of TableFieldSchema (Map<String, Object>) definitions.
     * Mirrors JetBrains' BigQueryJdbcHelper.getNestedType(List) filtering rules exactly.
     */
    static List<Node> parseFieldList(List<?> nestedTypes) {
        List<Node> result = new ArrayList<>();
        if (nestedTypes == null) {
            return result;
        }
        for (Object item : nestedTypes) {
            if (!(item instanceof Map)) {
                continue;
            }
            Map<?, ?> fieldMap = (Map<?, ?>) item;
            Object modeObj = fieldMap.get("mode");
            Object nameObj = fieldMap.get("name");
            Object typeObj = fieldMap.get("type");
            if (!(modeObj instanceof String) || !(nameObj instanceof String) || !(typeObj instanceof String)) {
                continue;
            }
            String mode = (String) modeObj;
            Object fieldsObj = fieldMap.get("fields");
            List<?> subFields = (fieldsObj instanceof List) ? (List<?>) fieldsObj : null;

            Node inner;
            if (subFields != null) {
                inner = new StructNode(parseFieldList(subFields));
            } else {
                inner = PrimitiveNode.INSTANCE;
            }
            if ("REPEATED".equals(mode)) {
                result.add(new ArrayNode(inner));
            } else {
                result.add(inner);
            }
        }
        return result;
    }

    private static List<?> getSimbaColumnMetadataList(ResultSetMetaData metaData) throws Exception {
        Field field = findDeclaredField(metaData.getClass(), "m_columnMetaData");
        if (field == null) {
            return null;
        }
        field.setAccessible(true);
        Object value = field.get(metaData);
        return (value instanceof List) ? (List<?>) value : null;
    }

    private static List<?> getNestedTypes(Object columnMetaData) throws Exception {
        if (columnMetaData == null) {
            return null;
        }
        Method method;
        try {
            method = columnMetaData.getClass().getMethod("getNestedTypes");
        } catch (NoSuchMethodException e) {
            return null;
        }
        Object result = method.invoke(columnMetaData);
        return (result instanceof List) ? (List<?>) result : null;
    }

    private static Field findDeclaredField(Class<?> clazz, String name) {
        Class<?> current = clazz;
        while (current != null && current != Object.class) {
            try {
                return current.getDeclaredField(name);
            } catch (NoSuchFieldException ignored) {
                current = current.getSuperclass();
            }
        }
        return null;
    }
}
