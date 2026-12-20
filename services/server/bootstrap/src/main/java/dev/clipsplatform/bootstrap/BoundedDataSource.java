package dev.clipsplatform.bootstrap;

// PostgreSQL 연결 수 상한. 공유 PostgreSQL(deploy/compose max_connections 120)과 어플라이언스(S 프로파일 0.5G)에서
// 요청이 몰려도 연결을 무한히 열지 않게 한다(docs/coding-rules.md §3.1 자원 고갈).
//
// 연결 풀(재사용)은 두지 않는다: 설정 API는 관리자 요청과 1초·5초 주기 읽기뿐이라 연결 비용(루프백 수 ms)이 문제가
// 되지 않고, 새 외부 의존성(풀 라이브러리)을 들이지 않는다. 동시에 열린 수만 세고 막는다.

import java.io.PrintWriter;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.SQLTransientConnectionException;
import java.time.Duration;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Logger;
import javax.sql.DataSource;

/** 동시 연결 수를 묶은 데이터 소스. 스레드 안전하다. */
final class BoundedDataSource implements DataSource {

    /** 빈 연결을 기다리는 최대 시간. 넘으면 요청은 503이 된다(설정 저장소를 쓸 수 없다). */
    static final Duration ACQUIRE_TIMEOUT = Duration.ofSeconds(5);

    private final DataSource target;
    private final Semaphore permits;
    private final int max;

    BoundedDataSource(DataSource target, int max) {
        this.target = target;
        this.max = max;
        this.permits = new Semaphore(max, true);
    }

    /** 지금 열린 연결 수(DatabaseStatus.connections_in_use). */
    int inUse() {
        return max - permits.availablePermits();
    }

    int max() {
        return max;
    }

    @Override
    public Connection getConnection() throws SQLException {
        try {
            if (!permits.tryAcquire(ACQUIRE_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS)) {
                throw new SQLTransientConnectionException("PostgreSQL 연결 상한(" + max + ")에서 빈 연결을 기다리다 시간이 지났다");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new SQLTransientConnectionException("PostgreSQL 연결을 기다리다 끊겼다", e);
        }
        try {
            Connection connection = target.getConnection();
            return (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(),
                    new Class<?>[] {Connection.class}, new Releasing(connection));
        } catch (SQLException | RuntimeException e) {
            permits.release();
            throw e;
        }
    }

    /** 다른 계정으로 여는 길은 쓰지 않는다(계정은 설정 한 곳에서만 정한다). */
    @Override
    public Connection getConnection(String username, String password) throws SQLException {
        throw new SQLFeatureNotSupportedException("계정은 설정에서만 정한다");
    }

    @Override
    public PrintWriter getLogWriter() throws SQLException {
        return target.getLogWriter();
    }

    @Override
    public void setLogWriter(PrintWriter out) throws SQLException {
        target.setLogWriter(out);
    }

    @Override
    public void setLoginTimeout(int seconds) throws SQLException {
        target.setLoginTimeout(seconds);
    }

    @Override
    public int getLoginTimeout() throws SQLException {
        return target.getLoginTimeout();
    }

    @Override
    public Logger getParentLogger() throws SQLFeatureNotSupportedException {
        return target.getParentLogger();
    }

    @Override
    public <T> T unwrap(Class<T> type) throws SQLException {
        return target.unwrap(type);
    }

    @Override
    public boolean isWrapperFor(Class<?> type) throws SQLException {
        return target.isWrapperFor(type);
    }

    /** {@code close()}에서 허가를 한 번만 돌려주는 연결 감싸개. 나머지 호출은 그대로 넘긴다. */
    private final class Releasing implements InvocationHandler {
        private final Connection connection;
        private final AtomicBoolean released = new AtomicBoolean();

        Releasing(Connection connection) {
            this.connection = connection;
        }

        @Override
        public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
            if ("close".equals(method.getName()) && method.getParameterCount() == 0) {
                try {
                    connection.close();
                } finally {
                    if (released.compareAndSet(false, true)) {
                        permits.release();
                    }
                }
                return null;
            }
            try {
                return method.invoke(connection, args);
            } catch (InvocationTargetException e) {
                // 드라이버가 던진 원래 예외(SQLException 등)를 그대로 올린다.
                throw e.getCause();
            }
        }
    }
}
