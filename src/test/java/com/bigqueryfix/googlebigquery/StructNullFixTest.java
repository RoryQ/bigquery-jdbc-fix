package com.bigqueryfix.googlebigquery;

import com.google.api.client.util.Data;
import com.google.api.services.bigquery.model.TableCell;
import com.google.api.services.bigquery.model.TableFieldSchema;
import com.simba.googlebigquery.dsi.dataengine.utilities.ColumnMetadata;
import com.simba.googlebigquery.googlebigquery.core.BQConnectionOptions;
import com.simba.googlebigquery.googlebigquery.dataengine.BQHTParser;
import com.simba.googlebigquery.googlebigquery.dataengine.BQRestParser;
import com.simba.googlebigquery.googlebigquery.dataengine.metadata.BQColumnMetadata;
import com.simba.googlebigquery.jdbc.common.SResultSetMetaData;
import com.simba.googlebigquery.support.ILogger;
import org.apache.avro.Schema;
import org.apache.avro.generic.GenericData;
import org.apache.avro.generic.GenericRecord;

import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.Driver;
import java.sql.DriverPropertyInfo;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Properties;
import java.util.logging.Logger;

/**
 * End-to-end test suite exercising:
 *   1. Real Simba 1.7.0 SResultSetMetaData / BQColumnMetadata / TableFieldSchema reflection.
 *   2. Exact replica of JetBrains' BigQueryGridColumnsManager (BQStructNode, BQArrayNode, BQPrimitiveNode).
 *   3. Regression proofs for DBE-17806, DBE-23219, DBE-24462, DBE-21002 and nested null/empty edge cases.
 */
public final class StructNullFixTest {

    private static final Object UNSET = new Object() {
        @Override
        public String toString() {
            return "<UNSET>";
        }
    };

    private static int passed = 0;

    public static void main(String[] args) throws Exception {
        testDBE23219_NullNestedStructRepro();
        testDBE17806_ArrayOfStructWithNullScalarField();
        testDBE24462_EmptyNestedArrayOfStructInsideStruct();
        testDBE21002_RepeatedRecordFirstFieldNull();
        testNestedEmptyPrimitiveArrayInsideStruct();
        testArrayOfStructWithNullNestedStructInElement0();
        testDeeplyNestedNullStructContainingArrayAndStruct();
        testTopLevelNullStructAndTopLevelEmptyArray();
        testEscapedStringsUnicodeAndSimbaMalformedArray();
        testTruncatedStructFieldsArray();
        testDriverIntegrationAndExceptionUnwrapping();
        testRealSimbaBQRestParserEndToEnd();
        testRealSimbaBQHTParserEndToEnd();
        testRealSimbaDriverLoadingAndServiceLoader();

        System.out.println("\nALL " + passed + " TEST SUITES PASSED!");
    }

    // -------------------------------------------------------------------------
    // 1. DBE-23219: DataGrip mis-aligns flattened columns when nested RECORD is NULL
    // -------------------------------------------------------------------------
    private static void testDBE23219_NullNestedStructRepro() throws Exception {
        // jsonPayload STRUCT<dest_instance STRUCT<managed_instance_group STRUCT<zone STRING>, zone STRING>, reporter STRING>
        TableFieldSchema mig = recordField("managed_instance_group", "NULLABLE",
                scalarField("zone", "STRING", "NULLABLE"));
        TableFieldSchema destInstance = recordField("dest_instance", "NULLABLE",
                mig,
                scalarField("zone", "STRING", "NULLABLE"));
        TableFieldSchema jsonPayload = recordField("jsonPayload", "NULLABLE",
                destInstance,
                scalarField("reporter", "STRING", "NULLABLE"));

        SResultSetMetaData md = buildSimbaMetaData(jsonPayload);
        JbTypeNode jbSchema = fromTableField(jsonPayload);

        // Row A: dest_instance = NULL, reporter = 'reporter1'
        String rowARaw = "{\"v\":{\"f\":[{\"v\":null},{\"v\":\"reporter1\"}]}}";
        // Row B: fully populated
        String rowBRaw = "{\"v\":{\"f\":[{\"v\":{\"f\":[{\"v\":{\"f\":[{\"v\":\"managed_instance_group_zone\"}]}},{\"v\":\"dest_instance_zone\"}]}},{\"v\":\"reporter2\"}]}}";

        // 1) Prove the JetBrains bug reproduces WITHOUT our fix:
        List<Object[]> buggyRowA = flattenWithJetBrains(jbSchema, rowARaw, 3);
        assertEquals("Buggy Row A shifts reporter1 into col 0", "reporter1", buggyRowA.get(0)[0]);
        assertEquals("Buggy Row A leaves col 2 UNSET", UNSET, buggyRowA.get(0)[2]);

        // 2) Run through FixedBigQueryDriver wrapping a ResultSet backed by real SResultSetMetaData:
        ResultSet rs = runThroughFixedDriver(md, Arrays.asList(
                new Object[]{rowARaw},
                new Object[]{rowBRaw}
        ));

        assertTrue("Row A exists", rs.next());
        String rowAFixed = (String) rs.getObject(1);
        List<Object[]> fixedRowA = flattenWithJetBrains(jbSchema, rowAFixed, 3);
        assertEquals("Row A produces 1 flattened row", 1, fixedRowA.size());
        assertRowEquals("DBE-23219 Row A aligned", new Object[]{null, null, "reporter1"}, fixedRowA.get(0));

        // Verify getString(String) label lookup also normalizes identically
        assertEquals("getString(label) matches getObject(1)", rowAFixed, rs.getString("jsonPayload"));

        assertTrue("Row B exists", rs.next());
        String rowBFixed = (String) rs.getObject(1);
        List<Object[]> fixedRowB = flattenWithJetBrains(jbSchema, rowBFixed, 3);
        assertEquals("Row B produces 1 flattened row", 1, fixedRowB.size());
        assertRowEquals("DBE-23219 Row B aligned",
                new Object[]{"managed_instance_group_zone", "dest_instance_zone", "reporter2"},
                fixedRowB.get(0));

        pass("testDBE23219_NullNestedStructRepro");
    }

    // -------------------------------------------------------------------------
    // 2. DBE-17806: ARRAY_AGG(STRUCT(COUNTRY, CAST(NULL AS STRING) AS HDP, QUANTITY))
    // -------------------------------------------------------------------------
    private static void testDBE17806_ArrayOfStructWithNullScalarField() throws Exception {
        TableFieldSchema demo = recordField("DEMO", "REPEATED",
                scalarField("COUNTRY", "STRING", "NULLABLE"),
                scalarField("HDP", "STRING", "NULLABLE"),
                scalarField("QUANTITY", "INTEGER", "NULLABLE"));

        SResultSetMetaData md = buildSimbaMetaData(demo);
        JbTypeNode jbSchema = fromTableField(demo);

        String raw = "{\"v\":["
                + "{\"v\":{\"f\":[{\"v\":\"US\"},{\"v\":null},{\"v\":\"12\"}]}},"
                + "{\"v\":{\"f\":[{\"v\":\"UK\"},{\"v\":null},{\"v\":\"56\"}]}},"
                + "{\"v\":{\"f\":[{\"v\":\"FR\"},{\"v\":null},{\"v\":\"33\"}]}}"
                + "]}";

        ResultSet rs = runThroughFixedDriver(md, Collections.singletonList(new Object[]{raw}));
        assertTrue("row exists", rs.next());
        List<Object[]> rows = flattenWithJetBrains(jbSchema, rs.getString(1), 3);
        assertEquals("3 array rows", 3, rows.size());
        assertRowEquals("US row", new Object[]{"US", null, "12"}, rows.get(0));
        assertRowEquals("UK row", new Object[]{"UK", null, "56"}, rows.get(1));
        assertRowEquals("FR row", new Object[]{"FR", null, "33"}, rows.get(2));

        pass("testDBE17806_ArrayOfStructWithNullScalarField");
    }

    // -------------------------------------------------------------------------
    // 3. DBE-24462: Empty nested ARRAY<STRUCT<...>> inside a STRUCT
    // -------------------------------------------------------------------------
    private static void testDBE24462_EmptyNestedArrayOfStructInsideStruct() throws Exception {
        TableFieldSchema productIds = recordField("product_ids", "REPEATED",
                scalarField("product_id", "STRING", "NULLABLE"),
                scalarField("retailer_id", "STRING", "NULLABLE"),
                scalarField("product_last_updated_at", "STRING", "NULLABLE"));
        TableFieldSchema adRequest = recordField("ad_request", "NULLABLE",
                productIds,
                scalarField("product_id", "STRING", "NULLABLE"),
                scalarField("retailer_id", "STRING", "NULLABLE"));

        SResultSetMetaData md = buildSimbaMetaData(adRequest);
        JbTypeNode jbSchema = fromTableField(adRequest);

        // product_ids is empty [], while outer product_id="SKU-999", retailer_id="RET-1"
        String rawEmptyArr = "{\"v\":{\"f\":[{\"v\":[]},{\"v\":\"SKU-999\"},{\"v\":\"RET-1\"}]}}";

        // 1) Prove JetBrains bug shifts SKU-999 into product_ids.product_id WITHOUT fix:
        List<Object[]> buggy = flattenWithJetBrains(jbSchema, rawEmptyArr, 5);
        assertEquals("Buggy shifts SKU-999 into col 0 (product_ids.product_id)", "SKU-999", buggy.get(0)[0]);
        assertEquals("Buggy shifts RET-1 into col 1 (product_ids.retailer_id)", "RET-1", buggy.get(0)[1]);

        // 2) With our fix:
        ResultSet rs = runThroughFixedDriver(md, Collections.singletonList(new Object[]{rawEmptyArr}));
        assertTrue("row exists", rs.next());
        List<Object[]> fixed = flattenWithJetBrains(jbSchema, (String) rs.getObject(1), 5);
        assertEquals("1 row", 1, fixed.size());
        assertRowEquals("DBE-24462 aligned",
                new Object[]{null, null, null, "SKU-999", "RET-1"},
                fixed.get(0));

        pass("testDBE24462_EmptyNestedArrayOfStructInsideStruct");
    }

    // -------------------------------------------------------------------------
    // 4. DBE-21002: REPEATED RECORD where first subfield is NULL
    // -------------------------------------------------------------------------
    private static void testDBE21002_RepeatedRecordFirstFieldNull() throws Exception {
        TableFieldSchema nested = recordField("nested", "REPEATED",
                scalarField("first", "STRING", "NULLABLE"),
                scalarField("second", "STRING", "NULLABLE"));
        SResultSetMetaData md = buildSimbaMetaData(nested);
        JbTypeNode jbSchema = fromTableField(nested);

        String raw = "{\"v\":[{\"v\":{\"f\":[{\"v\":null},{\"v\":\"a\"}]}},{\"v\":{\"f\":[{\"v\":\"b\"},{\"v\":\"b\"}]}}]}";
        ResultSet rs = runThroughFixedDriver(md, Collections.singletonList(new Object[]{raw}));
        assertTrue("row exists", rs.next());
        List<Object[]> fixed = flattenWithJetBrains(jbSchema, rs.getString(1), 2);
        assertEquals("2 rows", 2, fixed.size());
        assertRowEquals("row 0", new Object[]{null, "a"}, fixed.get(0));
        assertRowEquals("row 1", new Object[]{"b", "b"}, fixed.get(1));

        pass("testDBE21002_RepeatedRecordFirstFieldNull");
    }

    // -------------------------------------------------------------------------
    // 5. Empty nested ARRAY<STRING> inside a STRUCT
    // -------------------------------------------------------------------------
    private static void testNestedEmptyPrimitiveArrayInsideStruct() throws Exception {
        TableFieldSchema s = recordField("s", "NULLABLE",
                scalarField("tags", "STRING", "REPEATED"),
                scalarField("name", "STRING", "NULLABLE"));
        SResultSetMetaData md = buildSimbaMetaData(s);
        JbTypeNode jbSchema = fromTableField(s);

        String rawEmpty = "{\"v\":{\"f\":[{\"v\":[]},{\"v\":\"Alice\"}]}}";
        String rawPopulated = "{\"v\":{\"f\":[{\"v\":[{\"v\":\"t1\"},{\"v\":\"t2\"}]},{\"v\":\"Bob\"}]}}";

        // Prove bug without fix:
        List<Object[]> buggy = flattenWithJetBrains(jbSchema, rawEmpty, 2);
        assertEquals("Buggy shifts Alice into tags col", "Alice", buggy.get(0)[0]);

        ResultSet rs = runThroughFixedDriver(md, Arrays.asList(
                new Object[]{rawEmpty},
                new Object[]{rawPopulated}
        ));

        assertTrue("row 0", rs.next());
        List<Object[]> fixed0 = flattenWithJetBrains(jbSchema, (String) rs.getObject(1), 2);
        assertRowEquals("Empty primitive array padded", new Object[]{null, "Alice"}, fixed0.get(0));

        assertTrue("row 1", rs.next());
        List<Object[]> fixed1 = flattenWithJetBrains(jbSchema, (String) rs.getObject(1), 2);
        assertEquals("2 rows for 2 tags", 2, fixed1.size());
        assertRowEquals("Populated tag row 0", new Object[]{"t1", "Bob"}, fixed1.get(0));
        assertRowEquals("Populated tag row 1", new Object[]{"t2", UNSET}, fixed1.get(1));

        pass("testNestedEmptyPrimitiveArrayInsideStruct");
    }

    // -------------------------------------------------------------------------
    // 6. ARRAY<STRUCT<a STRUCT<x, y>, b STRING>> with NULL struct in element 0
    // -------------------------------------------------------------------------
    private static void testArrayOfStructWithNullNestedStructInElement0() throws Exception {
        TableFieldSchema a = recordField("a", "NULLABLE",
                scalarField("x", "INTEGER", "NULLABLE"),
                scalarField("y", "STRING", "NULLABLE"));
        TableFieldSchema items = recordField("items", "REPEATED",
                a,
                scalarField("b", "STRING", "NULLABLE"));
        SResultSetMetaData md = buildSimbaMetaData(items);
        JbTypeNode jbSchema = fromTableField(items);

        String raw = "{\"v\":["
                + "{\"v\":{\"f\":[{\"v\":null},{\"v\":\"first\"}]}},"
                + "{\"v\":{\"f\":[{\"v\":{\"f\":[{\"v\":\"10\"},{\"v\":\"ten\"}]}},{\"v\":\"second\"}]}}"
                + "]}";

        // Prove bug without fix:
        List<Object[]> buggy = flattenWithJetBrains(jbSchema, raw, 3);
        assertEquals("Buggy shifts 'first' into col 0 (items.a.x)", "first", buggy.get(0)[0]);

        ResultSet rs = runThroughFixedDriver(md, Collections.singletonList(new Object[]{raw}));
        assertTrue("row exists", rs.next());
        List<Object[]> fixed = flattenWithJetBrains(jbSchema, (String) rs.getObject(1), 3);
        assertEquals("2 rows", 2, fixed.size());
        assertRowEquals("elem 0 aligned", new Object[]{null, null, "first"}, fixed.get(0));
        assertRowEquals("elem 1 aligned", new Object[]{"10", "ten", "second"}, fixed.get(1));

        pass("testArrayOfStructWithNullNestedStructInElement0");
    }

    // -------------------------------------------------------------------------
    // 7. Deeply nested NULL struct containing both an ARRAY<STRUCT> and a STRUCT
    // -------------------------------------------------------------------------
    private static void testDeeplyNestedNullStructContainingArrayAndStruct() throws Exception {
        TableFieldSchema innerArr = recordField("arr", "REPEATED",
                scalarField("k", "STRING", "NULLABLE"),
                scalarField("v", "INTEGER", "NULLABLE"));
        TableFieldSchema innerStruct = recordField("sub", "NULLABLE",
                scalarField("p", "STRING", "NULLABLE"),
                scalarField("q", "STRING", "NULLABLE"));
        TableFieldSchema mid = recordField("mid", "NULLABLE", innerArr, innerStruct);
        TableFieldSchema root = recordField("root", "NULLABLE",
                mid,
                scalarField("after", "STRING", "NULLABLE"));

        SResultSetMetaData md = buildSimbaMetaData(root);
        JbTypeNode jbSchema = fromTableField(root);

        String raw = "{\"v\":{\"f\":[{\"v\":null},{\"v\":\"DONE\"}]}}";
        ResultSet rs = runThroughFixedDriver(md, Collections.singletonList(new Object[]{raw}));
        assertTrue("row exists", rs.next());
        List<Object[]> fixed = flattenWithJetBrains(jbSchema, (String) rs.getObject(1), 5);
        assertEquals("1 row", 1, fixed.size());
        assertRowEquals("5 columns aligned", new Object[]{null, null, null, null, "DONE"}, fixed.get(0));

        pass("testDeeplyNestedNullStructContainingArrayAndStruct");
    }

    // -------------------------------------------------------------------------
    // 8. Top-level NULL STRUCT (both Java null & {"v":null}) and top-level empty ARRAY
    // -------------------------------------------------------------------------
    private static void testTopLevelNullStructAndTopLevelEmptyArray() throws Exception {
        TableFieldSchema s = recordField("s", "NULLABLE",
                scalarField("a", "STRING", "NULLABLE"),
                scalarField("b", "INTEGER", "NULLABLE"));
        TableFieldSchema arr = recordField("arr", "REPEATED",
                scalarField("x", "STRING", "NULLABLE"),
                scalarField("y", "STRING", "NULLABLE"));
        TableFieldSchema tail = scalarField("tail", "STRING", "NULLABLE");

        SResultSetMetaData md = buildSimbaMetaData(s, arr, tail);
        ResultSet rs = runThroughFixedDriver(md, Arrays.asList(
                new Object[]{null, "{\"v\":[]}", "T1"},
                new Object[]{"{\"v\":null}", "{\"v\":[]}", "T2"}
        ));

        assertTrue("row 0", rs.next());
        // Top-level Java null stays null (preserves JDBC wasNull semantics)
        assertEquals("Java null stays null", null, rs.getObject(1));
        // Top-level empty array stays {"v":[]} (does not fabricate bogus row)
        assertEquals("Top-level empty array stays []", "{\"v\":[]}", rs.getObject(2));
        assertEquals("Primitive column untouched", "T1", rs.getObject(3));

        assertTrue("row 1", rs.next());
        // String {"v":null} expands to null-filled struct so both sub-columns show null
        List<Object[]> fixedS = flattenWithJetBrains(fromTableField(s), (String) rs.getObject(1), 2);
        assertRowEquals("Top-level JSON null struct padded", new Object[]{null, null}, fixedS.get(0));
        assertEquals("Top-level empty array stays []", "{\"v\":[]}", rs.getObject(2));
        assertEquals("Primitive column untouched", "T2", rs.getObject(3));

        pass("testTopLevelNullStructAndTopLevelEmptyArray");
    }

    // -------------------------------------------------------------------------
    // 9. Escaped quotes, backslashes, Unicode, embedded JSON, and Simba {"v":]}
    // -------------------------------------------------------------------------
    private static void testEscapedStringsUnicodeAndSimbaMalformedArray() throws Exception {
        TableFieldSchema s = recordField("s", "NULLABLE",
                recordField("nested", "NULLABLE", scalarField("a", "STRING", "NULLABLE")),
                scalarField("payload", "STRING", "NULLABLE"));
        SResultSetMetaData md = buildSimbaMetaData(s);
        JbTypeNode jbSchema = fromTableField(s);

        // String literally contains escaped quotes, backslashes, newline, unicode, and literal {"v":]}
        String trickyText = "say \"hi\" \\ line2\ncaf\u00e9 {\"v\":]}";
        String trickyJsonEscaped = "say \\\"hi\\\" \\\\ line2\\ncaf\\u00e9 {\\\"v\\\":]}";
        String raw = "{\"v\":{\"f\":[{\"v\":null},{\"v\":\"" + trickyJsonEscaped + "\"}]}}";

        ResultSet rs = runThroughFixedDriver(md, Collections.singletonList(new Object[]{raw}));
        assertTrue("row exists", rs.next());
        List<Object[]> fixed = flattenWithJetBrains(jbSchema, (String) rs.getObject(1), 2);
        assertRowEquals("Tricky string preserved verbatim", new Object[]{null, trickyText}, fixed.get(0));

        // Simba malformed {"v":]} fallback (inside a nested array)
        TableFieldSchema sArr = recordField("sArr", "NULLABLE",
                scalarField("tags", "STRING", "REPEATED"),
                scalarField("ok", "STRING", "NULLABLE"));
        SResultSetMetaData md2 = buildSimbaMetaData(sArr);
        String malformed = "{\"v\":{\"f\":[{\"v\":]},{\"v\":\"YES\"}]}}";
        ResultSet rs2 = runThroughFixedDriver(md2, Collections.singletonList(new Object[]{malformed}));
        assertTrue("row exists", rs2.next());
        List<Object[]> fixed2 = flattenWithJetBrains(fromTableField(sArr), (String) rs2.getObject(1), 2);
        assertRowEquals("Malformed {\"v\":]} repaired and aligned", new Object[]{null, "YES"}, fixed2.get(0));

        pass("testEscapedStringsUnicodeAndSimbaMalformedArray");
    }

    // -------------------------------------------------------------------------
    // 10. Truncated / short "f" array (missing trailing fields)
    // -------------------------------------------------------------------------
    private static void testTruncatedStructFieldsArray() throws Exception {
        TableFieldSchema inner = recordField("inner", "NULLABLE",
                scalarField("a", "STRING", "NULLABLE"),
                scalarField("b", "STRING", "NULLABLE"),
                scalarField("c", "STRING", "NULLABLE"));
        TableFieldSchema outer = recordField("outer", "NULLABLE",
                inner,
                scalarField("tail", "STRING", "NULLABLE"));
        SResultSetMetaData md = buildSimbaMetaData(outer);
        JbTypeNode jbSchema = fromTableField(outer);

        // inner only has 1 element instead of 3!
        String raw = "{\"v\":{\"f\":[{\"v\":{\"f\":[{\"v\":\"onlyA\"}]}},{\"v\":\"TAIL\"}]}}";
        ResultSet rs = runThroughFixedDriver(md, Collections.singletonList(new Object[]{raw}));
        assertTrue("row exists", rs.next());
        List<Object[]> fixed = flattenWithJetBrains(jbSchema, (String) rs.getObject(1), 4);
        assertRowEquals("Short inner struct padded to full width",
                new Object[]{"onlyA", null, null, "TAIL"},
                fixed.get(0));

        pass("testTruncatedStructFieldsArray");
    }

    // -------------------------------------------------------------------------
    // 11. JetBrains driver detection, Simba bridge, unwrapped metadata, SQLException propagation
    // -------------------------------------------------------------------------
    private static void testDriverIntegrationAndExceptionUnwrapping() throws Exception {
        // BigQueryJdbcHelper.detect(Driver, String) checks class name contains "googlebigquery"
        assertTrue("Driver class name contains googlebigquery",
                FixedBigQueryDriver.class.getName().toLowerCase().contains("googlebigquery"));

        TableFieldSchema s = recordField("s", "NULLABLE", scalarField("a", "STRING", "NULLABLE"));
        SResultSetMetaData md = buildSimbaMetaData(s);

        Object fakeInnerSimbaConn = new Object();
        Connection fakeDelegateConn = (Connection) Proxy.newProxyInstance(
                StructNullFixTest.class.getClassLoader(),
                new Class<?>[]{Connection.class, FixedBigQueryDriver.SimbaConnectionBridge.class},
                (proxy, method, args) -> {
                    if ("getConnection".equals(method.getName())) {
                        return fakeInnerSimbaConn;
                    }
                    if ("createStatement".equals(method.getName())) {
                        return (Statement) Proxy.newProxyInstance(
                                StructNullFixTest.class.getClassLoader(),
                                new Class<?>[]{Statement.class},
                                (sp, sm, sa) -> {
                                    if ("executeQuery".equals(sm.getName())) {
                                        if ("BAD SQL".equals(sa[0])) {
                                            throw new SQLException("Syntax error", "42000", 400);
                                        }
                                        return stubResultSet(md, Collections.emptyList());
                                    }
                                    return null;
                                });
                    }
                    return null;
                });

        FixedBigQueryDriver driver = new FixedBigQueryDriver(stubDriver(fakeDelegateConn));
        Connection conn = driver.connect("jdbc:bigquery://test", new Properties());

        // BigQueryIntermediateFacade reflects getConnection() on the Connection
        Object reflected = conn.getClass().getMethod("getConnection").invoke(conn);
        assertTrue("SimbaConnectionBridge.getConnection() delegates", reflected == fakeInnerSimbaConn);

        // ResultSet.getMetaData() MUST return the exact unwrapped SResultSetMetaData instance
        Statement stmt = conn.createStatement();
        ResultSet rs = stmt.executeQuery("SELECT 1");
        assertTrue("getMetaData() returns exact unwrapped SResultSetMetaData", rs.getMetaData() == md);
        assertTrue("getStatement() returns wrapped Statement", rs.getStatement() == stmt);
        assertTrue("stmt.getConnection() returns wrapped Connection", stmt.getConnection() == conn);

        // SQLException must NOT be wrapped in UndeclaredThrowableException
        boolean caughtSql = false;
        try {
            stmt.executeQuery("BAD SQL");
        } catch (SQLException expected) {
            caughtSql = "Syntax error".equals(expected.getMessage());
        }
        assertTrue("SQLException unwrapped cleanly", caughtSql);

        pass("testDriverIntegrationAndExceptionUnwrapping");
    }

    // =========================================================================
    // Exact Java replica of JetBrains' BigQueryGridColumnsManager flattening logic
    // (BQStructNode.set, BQArrayNode.set, BQPrimitiveNode.set)
    // =========================================================================

    private interface JbTypeNode {
        int[] set(List<Object[]> newRows, Object o, int row, int col, int totalCols);
    }

    private static final class JbPrimitiveNode implements JbTypeNode {
        @Override
        public int[] set(List<Object[]> newRows, Object o, int row, int col, int totalCols) {
            ensureRow(newRows, row, totalCols);
            newRows.get(row)[col] = o;
            return new int[]{1, 1};
        }
    }

    private static final class JbStructNode implements JbTypeNode {
        final List<JbTypeNode> children;

        JbStructNode(List<JbTypeNode> children) {
            this.children = children;
        }

        @Override
        public int[] set(List<Object[]> newRows, Object o, int row, int col, int totalCols) {
            if (!(o instanceof Map)) {
                return new int[]{0, 0}; // <-- Exact JetBrains BQStructNode.set() behavior!
            }
            Object fObj = ((Map<?, ?>) o).get("f");
            if (!(fObj instanceof List)) {
                return new int[]{0, 0};
            }
            List<?> list = (List<?>) fObj;
            int rowCount = 0;
            int colCount = 0;
            for (int i = 0; i < children.size(); i++) {
                if (i < list.size()) {
                    Object v = ((Map<?, ?>) list.get(i)).get("v");
                    int[] res = children.get(i).set(newRows, v, row, col + colCount, totalCols);
                    rowCount = Math.max(rowCount, res[0]);
                    colCount += res[1];
                }
            }
            return new int[]{rowCount, colCount};
        }
    }

    private static final class JbArrayNode implements JbTypeNode {
        final JbTypeNode child;

        JbArrayNode(JbTypeNode child) {
            this.child = child;
        }

        @Override
        public int[] set(List<Object[]> newRows, Object o, int row, int col, int totalCols) {
            if (!(o instanceof List)) {
                return new int[]{0, 0}; // <-- Exact JetBrains BQArrayNode.set() behavior!
            }
            List<?> list = (List<?>) o;
            int rowCount = 0;
            int colCount = 0;
            for (Object item : list) {
                Object v = ((Map<?, ?>) item).get("v");
                int[] res = child.set(newRows, v, row + rowCount, col, totalCols);
                rowCount += res[0];
                colCount = Math.max(colCount, res[1]);
            }
            return new int[]{rowCount, colCount};
        }
    }

    private static List<Object[]> flattenWithJetBrains(JbTypeNode root, String json, int totalCols) {
        List<Object[]> rows = new ArrayList<>();
        ensureRow(rows, 0, totalCols);
        Object parsed = MiniJson.parse(json);
        Object v = ((Map<?, ?>) parsed).get("v");
        root.set(rows, v, 0, 0, totalCols);
        return rows;
    }

    private static void ensureRow(List<Object[]> rows, int rowIdx, int totalCols) {
        while (rows.size() <= rowIdx) {
            Object[] r = new Object[totalCols];
            Arrays.fill(r, UNSET);
            rows.add(r);
        }
    }

    private static JbTypeNode fromTableField(TableFieldSchema field) {
        JbTypeNode inner;
        if (field.getFields() != null) {
            List<JbTypeNode> kids = new ArrayList<>();
            for (TableFieldSchema sub : field.getFields()) {
                kids.add(fromTableField(sub));
            }
            inner = new JbStructNode(kids);
        } else {
            inner = new JbPrimitiveNode();
        }
        return "REPEATED".equals(field.getMode()) ? new JbArrayNode(inner) : inner;
    }

    // =========================================================================
    // Simba metadata & JDBC test helpers
    // =========================================================================

    private static TableFieldSchema scalarField(String name, String type, String mode) {
        TableFieldSchema f = new TableFieldSchema();
        f.setName(name);
        f.setType(type);
        f.setMode(mode);
        return f;
    }

    private static TableFieldSchema recordField(String name, String mode, TableFieldSchema... fields) {
        TableFieldSchema f = new TableFieldSchema();
        f.setName(name);
        f.setType("RECORD");
        f.setMode(mode);
        f.setFields(Arrays.asList(fields));
        return f;
    }

    // -------------------------------------------------------------------------
    // 12. Real Simba BQRestParser.structToString -> FixedBigQueryDriver -> JetBrains flattener
    // -------------------------------------------------------------------------
    private static void testRealSimbaBQRestParserEndToEnd() throws Exception {
        TableFieldSchema mig = recordField("managed_instance_group", "NULLABLE",
                scalarField("zone", "STRING", "NULLABLE"));
        TableFieldSchema destInstance = recordField("dest_instance", "NULLABLE",
                mig,
                scalarField("zone", "STRING", "NULLABLE"));
        TableFieldSchema jsonPayload = recordField("jsonPayload", "NULLABLE",
                destInstance,
                scalarField("reporter", "STRING", "NULLABLE"));

        BQConnectionOptions opts = new BQConnectionOptions();
        opts.m_queryDialect = BQConnectionOptions.QueryDialect.SQL;
        BQColumnMetadata colMeta = new BQColumnMetadata(noopLogger(), "proj", "ds", "tbl", jsonPayload, opts);
        SResultSetMetaData md = new SResultSetMetaData(
                new ArrayList<>(Collections.singletonList(colMeta)), noopLogger(), null);

        // Construct exact BigQuery REST API TableCell structure for Row A (dest_instance = null, reporter = "reporter1").
        // google-api-client deserializes JSON null inside untyped Map values as Data.NULL_OBJECT.
        ArrayList<Object> innerF = new ArrayList<>();
        LinkedHashMap<String, Object> nullDest = new LinkedHashMap<>();
        nullDest.put("v", Data.nullOf(Object.class));
        innerF.add(nullDest);
        LinkedHashMap<String, Object> repCell = new LinkedHashMap<>();
        repCell.put("v", "reporter1");
        innerF.add(repCell);
        LinkedHashMap<String, Object> structMap = new LinkedHashMap<>();
        structMap.put("f", innerF);
        TableCell tableCell = new TableCell();
        tableCell.setV(structMap);

        // Invoke REAL Simba 1.7.0 BQRestParser.structToString
        StringBuilder simbaOut = new StringBuilder();
        BQRestParser.structToString(0, colMeta, simbaOut, Collections.singletonList(tableCell));
        String simbaJson = simbaOut.toString();

        // Prove real Simba 1.7.0 REST parser output triggers JetBrains' misalignment bug!
        JbTypeNode jbSchema = fromTableField(jsonPayload);
        List<Object[]> buggy = flattenWithJetBrains(jbSchema, simbaJson, 3);
        assertEquals("Real Simba 1.7.0 REST output shifts reporter1 into col 0", "reporter1", buggy.get(0)[0]);

        // Pass real Simba 1.7.0 output through FixedBigQueryDriver:
        ResultSet rs = runThroughFixedDriver(md, Collections.singletonList(new Object[]{simbaJson}));
        assertTrue("row exists", rs.next());
        List<Object[]> fixed = flattenWithJetBrains(jbSchema, (String) rs.getObject(1), 3);
        assertRowEquals("Real Simba 1.7.0 REST -> FixedBigQueryDriver -> JetBrains aligned",
                new Object[]{null, null, "reporter1"},
                fixed.get(0));

        pass("testRealSimbaBQRestParserEndToEnd");
    }

    // -------------------------------------------------------------------------
    // 13. Real Simba BQHTParser.avroToString (Storage Read API) -> FixedBigQueryDriver -> JetBrains
    // -------------------------------------------------------------------------
    private static void testRealSimbaBQHTParserEndToEnd() throws Exception {
        TableFieldSchema mig = recordField("managed_instance_group", "NULLABLE",
                scalarField("zone", "STRING", "NULLABLE"));
        TableFieldSchema destInstance = recordField("dest_instance", "NULLABLE",
                mig,
                scalarField("zone", "STRING", "NULLABLE"));
        TableFieldSchema jsonPayload = recordField("jsonPayload", "NULLABLE",
                destInstance,
                scalarField("reporter", "STRING", "NULLABLE"));
        SResultSetMetaData md = buildSimbaMetaData(jsonPayload);

        // Build matching Avro schema for Storage Read API
        String avroJson = "{"
                + "\"type\":\"record\",\"name\":\"jsonPayload\",\"fields\":["
                + "  {\"name\":\"dest_instance\",\"type\":[\"null\",{\"type\":\"record\",\"name\":\"dest_instance\",\"fields\":["
                + "    {\"name\":\"managed_instance_group\",\"type\":[\"null\",{\"type\":\"record\",\"name\":\"mig\",\"fields\":["
                + "      {\"name\":\"zone\",\"type\":[\"null\",\"string\"]}"
                + "    ]}]},"
                + "    {\"name\":\"zone\",\"type\":[\"null\",\"string\"]}"
                + "  ]}]},"
                + "  {\"name\":\"reporter\",\"type\":[\"null\",\"string\"]}"
                + "]}";
        Schema avroSchema = new Schema.Parser().parse(avroJson);
        GenericRecord rowARecord = new GenericData.Record(avroSchema);
        rowARecord.put("dest_instance", null);
        rowARecord.put("reporter", "reporter1");

        // Invoke REAL Simba 1.7.0 BQHTParser.avroToString (High-Throughput API path)
        StringBuilder htOut = new StringBuilder();
        BQHTParser.avroToString(noopLogger(), rowARecord, Schema.Type.RECORD, htOut, null, avroSchema, -1, null);
        String simbaHtJson = htOut.toString();

        // Prove real Simba 1.7.0 HT API output ALSO triggers JetBrains' misalignment bug!
        JbTypeNode jbSchema = fromTableField(jsonPayload);
        List<Object[]> buggy = flattenWithJetBrains(jbSchema, simbaHtJson, 3);
        assertEquals("Real Simba 1.7.0 HT output shifts reporter1 into col 0", "reporter1", buggy.get(0)[0]);

        // Pass real Simba 1.7.0 HT API output through FixedBigQueryDriver:
        ResultSet rs = runThroughFixedDriver(md, Collections.singletonList(new Object[]{simbaHtJson}));
        assertTrue("row exists", rs.next());
        List<Object[]> fixed = flattenWithJetBrains(jbSchema, (String) rs.getObject(1), 3);
        assertRowEquals("Real Simba 1.7.0 HT -> FixedBigQueryDriver -> JetBrains aligned",
                new Object[]{null, null, "reporter1"},
                fixed.get(0));

        pass("testRealSimbaBQHTParserEndToEnd");
    }

    // -------------------------------------------------------------------------
    // 14. Real Simba Driver instantiation & META-INF/services discovery from JAR
    // -------------------------------------------------------------------------
    private static void testRealSimbaDriverLoadingAndServiceLoader() throws Exception {
        FixedBigQueryDriver driver = new FixedBigQueryDriver();
        assertTrue("acceptsURL delegates to real Simba driver for jdbc:bigquery://",
                driver.acceptsURL("jdbc:bigquery://https://www.googleapis.com/bigquery/v2:443;ProjectId=my-proj;"));
        assertTrue("acceptsURL rejects unrelated JDBC URLs",
                !driver.acceptsURL("jdbc:postgresql://localhost/db"));
        assertTrue("getMajorVersion delegates to Simba (>=1)", driver.getMajorVersion() >= 1);

        boolean foundViaServiceLoader = false;
        for (Driver d : java.util.ServiceLoader.load(Driver.class)) {
            if (d instanceof FixedBigQueryDriver) {
                foundViaServiceLoader = true;
                break;
            }
        }
        assertTrue("FixedBigQueryDriver discovered via ServiceLoader", foundViaServiceLoader);

        pass("testRealSimbaDriverLoadingAndServiceLoader");
    }

    private static ILogger noopLogger() {
        return (ILogger) Proxy.newProxyInstance(
                StructNullFixTest.class.getClassLoader(),
                new Class<?>[]{ILogger.class},
                (p, m, a) -> {
                    if (m.getReturnType() == boolean.class) return Boolean.FALSE;
                    if (m.getReturnType() == int.class) return 0;
                    return null;
                });
    }

    private static SResultSetMetaData buildSimbaMetaData(TableFieldSchema... columns) throws Exception {
        BQConnectionOptions opts = new BQConnectionOptions();
        opts.m_queryDialect = BQConnectionOptions.QueryDialect.SQL;
        ILogger logger = noopLogger();
        ArrayList<ColumnMetadata> metaList = new ArrayList<>();
        for (TableFieldSchema col : columns) {
            metaList.add(new BQColumnMetadata(logger, "proj", "ds", "tbl", col, opts));
        }
        return new SResultSetMetaData(metaList, logger, null);
    }

    private static ResultSet runThroughFixedDriver(ResultSetMetaData md, List<Object[]> rows) throws SQLException {
        ResultSet rawRs = stubResultSet(md, rows);
        Statement rawStmt = (Statement) Proxy.newProxyInstance(
                StructNullFixTest.class.getClassLoader(),
                new Class<?>[]{Statement.class},
                (proxy, method, args) -> "executeQuery".equals(method.getName()) ? rawRs : null);
        Connection rawConn = (Connection) Proxy.newProxyInstance(
                StructNullFixTest.class.getClassLoader(),
                new Class<?>[]{Connection.class},
                (proxy, method, args) -> "createStatement".equals(method.getName()) ? rawStmt : null);
        FixedBigQueryDriver driver = new FixedBigQueryDriver(stubDriver(rawConn));
        Connection conn = driver.connect("jdbc:bigquery://test", new Properties());
        return conn.createStatement().executeQuery("SELECT * FROM test");
    }

    private static Driver stubDriver(Connection conn) {
        return new Driver() {
            @Override public Connection connect(String url, Properties info) { return conn; }
            @Override public boolean acceptsURL(String url) { return true; }
            @Override public DriverPropertyInfo[] getPropertyInfo(String url, Properties info) { return new DriverPropertyInfo[0]; }
            @Override public int getMajorVersion() { return 1; }
            @Override public int getMinorVersion() { return 7; }
            @Override public boolean jdbcCompliant() { return false; }
            @Override public Logger getParentLogger() throws SQLFeatureNotSupportedException { throw new SQLFeatureNotSupportedException(); }
        };
    }

    private static ResultSet stubResultSet(ResultSetMetaData md, List<Object[]> rows) {
        Map<String, Integer> colByName = new LinkedHashMap<>();
        try {
            for (int i = 1; i <= md.getColumnCount(); i++) {
                colByName.put(md.getColumnLabel(i), i);
            }
        } catch (SQLException e) {
            throw new RuntimeException(e);
        }
        int[] cursor = new int[]{-1};
        return (ResultSet) Proxy.newProxyInstance(
                StructNullFixTest.class.getClassLoader(),
                new Class<?>[]{ResultSet.class},
                (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "next":
                            cursor[0]++;
                            return cursor[0] < rows.size();
                        case "getMetaData":
                            return md;
                        case "findColumn":
                            Integer idx = colByName.get((String) args[0]);
                            if (idx == null) throw new SQLException("Unknown column: " + args[0]);
                            return idx;
                        case "getObject":
                        case "getString":
                        case "getNString": {
                            int c = (args[0] instanceof Integer)
                                    ? (Integer) args[0]
                                    : colByName.get((String) args[0]);
                            return rows.get(cursor[0])[c - 1];
                        }
                        default:
                            return null;
                    }
                });
    }

    // =========================================================================
    // Assertions
    // =========================================================================

    private static void assertTrue(String msg, boolean cond) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
    }

    private static void assertEquals(String msg, Object expected, Object actual) {
        if (!Objects.equals(expected, actual)) {
            throw new AssertionError("FAIL: " + msg + " | expected=" + expected + " actual=" + actual);
        }
    }

    private static void assertRowEquals(String msg, Object[] expected, Object[] actual) {
        if (!Arrays.equals(expected, actual)) {
            throw new AssertionError("FAIL: " + msg
                    + "\n  expected=" + Arrays.toString(expected)
                    + "\n  actual  =" + Arrays.toString(actual));
        }
    }

    private static void pass(String name) {
        passed++;
        System.out.println("PASS: " + name);
    }
}
