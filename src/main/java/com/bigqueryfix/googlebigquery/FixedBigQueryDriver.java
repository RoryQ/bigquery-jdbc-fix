package com.bigqueryfix.googlebigquery;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.CallableStatement;
import java.sql.Connection;
import java.sql.Driver;
import java.sql.DriverPropertyInfo;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.Statement;
import java.util.Properties;
import java.util.logging.Logger;

/**
 * Drop-in JDBC wrapper around Magnitude's Simba BigQuery JDBC driver
 * ({@code com.simba.googlebigquery.jdbc42.Driver}) that fixes flattened STRUCT/RECORD
 * column misalignment in IntelliJ IDEA / DataGrip / GoLand (DBE-17806, DBE-23219, DBE-24462).
 *
 * Package name deliberately contains "googlebigquery" so JetBrains' BigQueryJdbcHelper.detect()
 * automatically recognizes this driver as Google BigQuery.
 */
public final class FixedBigQueryDriver implements Driver {

    private static final String SIMBA_DRIVER_CLASS = "com.simba.googlebigquery.jdbc42.Driver";

    private volatile Driver simbaDriver;

    public FixedBigQueryDriver() {
    }

    /** Package-private constructor for unit tests with a mock/stub delegate driver. */
    FixedBigQueryDriver(Driver delegate) {
        this.simbaDriver = delegate;
    }

    private Driver delegate() throws SQLException {
        Driver d = simbaDriver;
        if (d == null) {
            synchronized (this) {
                d = simbaDriver;
                if (d == null) {
                    try {
                        ClassLoader cl = FixedBigQueryDriver.class.getClassLoader();
                        Class<?> driverClass = Class.forName(SIMBA_DRIVER_CLASS, true, cl);
                        d = (Driver) driverClass.getDeclaredConstructor().newInstance();
                        simbaDriver = d;
                    } catch (Exception e) {
                        throw new SQLException(
                                "Failed to load underlying Simba BigQuery JDBC driver (" + SIMBA_DRIVER_CLASS
                                        + "). Ensure GoogleBigQueryJDBC42.jar and its dependencies are added alongside this JAR.",
                                e);
                    }
                }
            }
        }
        return d;
    }

    @Override
    public Connection connect(String url, Properties info) throws SQLException {
        Connection raw = delegate().connect(url, info);
        if (raw == null) {
            return null;
        }
        return wrapConnection(raw);
    }

    @Override
    public boolean acceptsURL(String url) throws SQLException {
        return delegate().acceptsURL(url);
    }

    @Override
    public DriverPropertyInfo[] getPropertyInfo(String url, Properties info) throws SQLException {
        return delegate().getPropertyInfo(url, info);
    }

    @Override
    public int getMajorVersion() {
        try {
            return delegate().getMajorVersion();
        } catch (SQLException e) {
            return 1;
        }
    }

    @Override
    public int getMinorVersion() {
        try {
            return delegate().getMinorVersion();
        } catch (SQLException e) {
            return 0;
        }
    }

    @Override
    public boolean jdbcCompliant() {
        try {
            return delegate().jdbcCompliant();
        } catch (SQLException e) {
            return false;
        }
    }

    @Override
    public Logger getParentLogger() throws SQLFeatureNotSupportedException {
        try {
            return delegate().getParentLogger();
        } catch (SQLFeatureNotSupportedException e) {
            throw e;
        } catch (SQLException e) {
            throw new SQLFeatureNotSupportedException(e);
        }
    }

    /**
     * Exposes Simba's internal {@code getConnection()} method on the Connection proxy so
     * JetBrains' {@code BigQueryIntermediateFacade.getConnectionSetting()} reflection continues
     * to read {@code m_projectId} and {@code m_defaultDataSet}.
     */
    public interface SimbaConnectionBridge {
        Object getConnection();
    }

    static Connection wrapConnection(Connection delegate) {
        ClassLoader cl = FixedBigQueryDriver.class.getClassLoader();
        return (Connection) Proxy.newProxyInstance(
                cl,
                new Class<?>[]{Connection.class, SimbaConnectionBridge.class},
                new ConnectionHandler(delegate));
    }

    static Statement wrapStatement(Statement delegate, Connection wrappedConn) {
        if (delegate == null) {
            return null;
        }
        Class<?> iface;
        if (delegate instanceof CallableStatement) {
            iface = CallableStatement.class;
        } else if (delegate instanceof PreparedStatement) {
            iface = PreparedStatement.class;
        } else {
            iface = Statement.class;
        }
        ClassLoader cl = FixedBigQueryDriver.class.getClassLoader();
        return (Statement) Proxy.newProxyInstance(
                cl,
                new Class<?>[]{iface},
                new StatementHandler(delegate, wrappedConn));
    }

    static ResultSet wrapResultSet(ResultSet delegate, Statement wrappedStmt) {
        if (delegate == null) {
            return null;
        }
        ClassLoader cl = FixedBigQueryDriver.class.getClassLoader();
        return (ResultSet) Proxy.newProxyInstance(
                cl,
                new Class<?>[]{ResultSet.class},
                new ResultSetHandler(delegate, wrappedStmt));
    }

    private static Object invokeTarget(Object target, Method method, Object[] args) throws Throwable {
        try {
            return method.invoke(target, args);
        } catch (InvocationTargetException e) {
            throw e.getTargetException();
        }
    }

    private static Object handleCommon(Object proxy, Object delegate, Method method, Object[] args) throws Throwable {
        String name = method.getName();
        int paramCount = method.getParameterCount();
        if (paramCount == 1 && "equals".equals(name)) {
            return proxy == args[0] || delegate.equals(args[0]);
        }
        if (paramCount == 0 && "hashCode".equals(name)) {
            return delegate.hashCode();
        }
        if (paramCount == 0 && "toString".equals(name)) {
            return delegate.toString();
        }
        if (paramCount == 1 && "isWrapperFor".equals(name) && args[0] instanceof Class) {
            Class<?> iface = (Class<?>) args[0];
            if (iface.isInstance(proxy)) {
                return Boolean.TRUE;
            }
            return invokeTarget(delegate, method, args);
        }
        if (paramCount == 1 && "unwrap".equals(name) && args[0] instanceof Class) {
            Class<?> iface = (Class<?>) args[0];
            if (iface.isInstance(proxy)) {
                return iface.cast(proxy);
            }
            return invokeTarget(delegate, method, args);
        }
        return NOT_HANDLED;
    }

    private static final Object NOT_HANDLED = new Object();

    private static final class ConnectionHandler implements InvocationHandler {
        private final Connection delegate;

        ConnectionHandler(Connection delegate) {
            this.delegate = delegate;
        }

        @Override
        public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
            Object common = handleCommon(proxy, delegate, method, args);
            if (common != NOT_HANDLED) {
                return common;
            }
            String name = method.getName();
            if ("getConnection".equals(name) && method.getParameterCount() == 0) {
                try {
                    Method m = delegate.getClass().getMethod("getConnection");
                    m.setAccessible(true);
                    return m.invoke(delegate);
                } catch (NoSuchMethodException e) {
                    return null;
                } catch (InvocationTargetException e) {
                    throw e.getTargetException();
                }
            }
            Object result = invokeTarget(delegate, method, args);
            if (result instanceof Statement
                    && ("createStatement".equals(name)
                    || "prepareStatement".equals(name)
                    || "prepareCall".equals(name))) {
                return wrapStatement((Statement) result, (Connection) proxy);
            }
            return result;
        }
    }

    private static final class StatementHandler implements InvocationHandler {
        private final Statement delegate;
        private final Connection wrappedConn;

        StatementHandler(Statement delegate, Connection wrappedConn) {
            this.delegate = delegate;
            this.wrappedConn = wrappedConn;
        }

        @Override
        public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
            Object common = handleCommon(proxy, delegate, method, args);
            if (common != NOT_HANDLED) {
                return common;
            }
            String name = method.getName();
            if ("getConnection".equals(name) && method.getParameterCount() == 0) {
                return wrappedConn;
            }
            Object result = invokeTarget(delegate, method, args);
            if (result instanceof ResultSet) {
                return wrapResultSet((ResultSet) result, (Statement) proxy);
            }
            return result;
        }
    }

    private static final class ResultSetHandler implements InvocationHandler {
        private final ResultSet delegate;
        private final Statement wrappedStmt;
        private boolean schemaInitialized;
        private StructSchema.Node[] columnSchemas;

        ResultSetHandler(ResultSet delegate, Statement wrappedStmt) {
            this.delegate = delegate;
            this.wrappedStmt = wrappedStmt;
        }

        private StructSchema.Node schemaForColumn(int colIndex) {
            if (!schemaInitialized) {
                schemaInitialized = true;
                try {
                    ResultSetMetaData md = delegate.getMetaData();
                    columnSchemas = StructSchema.extractColumns(md);
                } catch (Throwable ignored) {
                    columnSchemas = null;
                }
            }
            if (columnSchemas == null || colIndex < 1 || colIndex >= columnSchemas.length) {
                return null;
            }
            return columnSchemas[colIndex];
        }

        @Override
        public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
            Object common = handleCommon(proxy, delegate, method, args);
            if (common != NOT_HANDLED) {
                return common;
            }
            String name = method.getName();
            if ("getStatement".equals(name) && method.getParameterCount() == 0 && wrappedStmt != null) {
                return wrappedStmt;
            }
            // IMPORTANT: getMetaData() intentionally returns Simba's unwrapped SResultSetMetaData
            // so BigQueryJdbcHelper can reflect m_columnMetaData / BQColumnMetadata.getNestedTypes()
            // and keep createInfoIfNeeded() bypassing LobInfo truncation for STRUCT/ARRAY columns.
            Object result = invokeTarget(delegate, method, args);
            if (result instanceof String && isValueGetter(name, method.getParameterTypes())) {
                int colIndex = resolveColumnIndex(args[0]);
                StructSchema.Node schema = schemaForColumn(colIndex);
                if (schema != null) {
                    return StructNullNormalizer.normalize((String) result, schema);
                }
            }
            return result;
        }

        private static boolean isValueGetter(String name, Class<?>[] paramTypes) {
            if (paramTypes.length == 0) {
                return false;
            }
            if (paramTypes[0] != int.class && paramTypes[0] != String.class) {
                return false;
            }
            if ("getObject".equals(name)) {
                return paramTypes.length == 1
                        || (paramTypes.length == 2
                        && (paramTypes[1] == java.util.Map.class || paramTypes[1] == Class.class));
            }
            return ("getString".equals(name) || "getNString".equals(name)) && paramTypes.length == 1;
        }

        private int resolveColumnIndex(Object colArg) throws SQLException {
            if (colArg instanceof Integer) {
                return (Integer) colArg;
            }
            if (colArg instanceof String) {
                return delegate.findColumn((String) colArg);
            }
            return -1;
        }
    }
}
