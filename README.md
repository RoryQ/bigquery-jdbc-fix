# BigQuery Struct Null Alignment Fix (IntelliJ / DataGrip / GoLand)

A lightweight, zero-dependency JDBC wrapper around Magnitude's **Simba Google BigQuery JDBC driver** (`com.simba.googlebigquery.jdbc42.Driver`) that fixes flattened `STRUCT` / `RECORD` sub-column misalignment in JetBrains IDEs ([DBE-17806](https://youtrack.jetbrains.com/issue/DBE-17806), [DBE-23219](https://youtrack.jetbrains.com/issue/DBE-23219), [DBE-24462](https://youtrack.jetbrains.com/issue/DBE-24462)).

## Why the Bug Happens

In JetBrains' `BigQueryGridColumnsManager`:
* `BQStructNode.set()` returns `(rowCount=0, columnCount=0)` when a nested `STRUCT` field is `null` instead of a `{"f":[...]}` map.
* `BQArrayNode.set()` returns `(rowCount=0, columnCount=0)` when a nested `ARRAY` field inside a `STRUCT` is `null` or empty `[]`.
* The parent `BQStructNode` advances its column cursor by the child's returned `columnCount` (`0`), causing all subsequent sibling fields to shift left into the wrong sub-columns.

## How This Wrapper Fixes It

`com.bigqueryfix.googlebigquery.FixedBigQueryDriver` delegates all connections and queries to Simba while:
1. Keeping Simba's `SResultSetMetaData` unwrapped so JetBrains' `BigQueryJdbcHelper` still extracts full `STRUCT<...>` / `ARRAY<STRUCT<...>>` metadata and builds all flattened sub-columns.
2. Keeping `"googlebigquery"` in the driver class name and bridging Simba's `getConnection()` method so JetBrains' BigQuery dialect, auth providers (OAuth / ADC / Service Account), and logging continue working seamlessly.
3. Normalizing Simba's `{"v": ...}` JSON strings on `STRUCT` and `ARRAY<STRUCT>` columns using the column's schema from `BQColumnMetadata.getNestedTypes()`:
   * Expands `null` nested `STRUCT`s into schema-shaped `{"f":[{"v":null}, ...]}` skeletons.
   * Pads empty or `null` nested `ARRAY`s *inside* a `STRUCT` with a single null-skeleton element so `BQArrayNode.set()` advances by the exact sub-column width.
   * Pads missing/truncated trailing fields and handles Simba's malformed `{"v":]}` payload fallback.

## Setup in IntelliJ IDEA / DataGrip / GoLand

1. Open **Database** tool window → **Data Sources and Drivers** → **Drivers** tab → **Google BigQuery**.
2. Under **Driver Files**:
   * Keep your existing Simba driver files (e.g., `Google BigQuery 1.6.1` or `1.7.0`).
   * Click **+** → **Custom JARs...** and add `bigquery-struct-null-fix.jar` (built via `./build.sh` or downloaded from the GitHub Releases page).
3. Change **Class** from `com.simba.googlebigquery.jdbc42.Driver` to:
   `com.bigqueryfix.googlebigquery.FixedBigQueryDriver`
4. Click **Apply** and **OK**, then reconnect your BigQuery data source.

## Verification Query

Run this self-contained BigQuery query (no tables or datasets needed, 0 bytes scanned) before and after switching the driver class. It covers a `NULL` nested `STRUCT` ([DBE-23219](https://youtrack.jetbrains.com/issue/DBE-23219)), an empty nested `ARRAY<STRUCT>` ([DBE-24462](https://youtrack.jetbrains.com/issue/DBE-24462)), and a `NULL` scalar field inside an `ARRAY<STRUCT>` ([DBE-17806](https://youtrack.jetbrains.com/issue/DBE-17806)):

```sql
WITH sample AS (
  SELECT
    'row_a_null_and_empty' AS case_name,
    STRUCT(
      CAST(NULL AS STRUCT<
        managed_instance_group STRUCT<zone STRING>,
        zone STRING
      >) AS dest_instance,
      ARRAY<STRUCT<tag_key STRING, tag_value STRING>>[] AS tags,
      'reporter1' AS reporter
    ) AS payload
  UNION ALL
  SELECT
    'row_b_populated' AS case_name,
    STRUCT(
      STRUCT(
        STRUCT('us-central1-a' AS zone) AS managed_instance_group,
        'us-central1-b' AS zone
      ) AS dest_instance,
      [
        STRUCT('env' AS tag_key, CAST(NULL AS STRING) AS tag_value),
        STRUCT('team' AS tag_key, 'platform' AS tag_value)
      ] AS tags,
      'reporter2' AS reporter
    ) AS payload
)
SELECT * FROM sample ORDER BY case_name;
```

**Without the fix (default Simba driver)** — `reporter1` shifts left by 4 columns into `payload.dest_instance.managed_instance_group.zone`:

| case_name | payload.dest_instance.managed_instance_group.zone | payload.dest_instance.zone | payload.tags.tag_key | payload.tags.tag_value | payload.reporter |
|---|---|---|---|---|---|
| `row_a_null_and_empty` | **`reporter1`** *(wrong column!)* | | | | |
| `row_b_populated` | `us-central1-a` | `us-central1-b` | `env` | `null` | `reporter2` |
| | | | `team` | `platform` | |

**With `FixedBigQueryDriver`** — `reporter1` stays aligned in `payload.reporter`:

| case_name | payload.dest_instance.managed_instance_group.zone | payload.dest_instance.zone | payload.tags.tag_key | payload.tags.tag_value | payload.reporter |
|---|---|---|---|---|---|
| `row_a_null_and_empty` | `null` | `null` | `null` | `null` | **`reporter1`** |
| `row_b_populated` | `us-central1-a` | `us-central1-b` | `env` | `null` | `reporter2` |
| | | | `team` | `platform` | |

## Rebuild & Test

Building the JAR requires only a JDK 17+ (`JAVA_HOME` or `javac` on `PATH`) and Python 3:

```bash
./build.sh
```

To also run the integration tests against Simba's classes, unzip Google's official Simba BigQuery JDBC driver into `simba/` before running `./build.sh`:

```bash
mkdir -p simba && cd simba
curl -fSLO https://storage.googleapis.com/simba-bq-release/jdbc/SimbaJDBCDriverforGoogleBigQuery42_1.7.0.1001.zip
unzip -q SimbaJDBCDriverforGoogleBigQuery42_1.7.0.1001.zip
```
