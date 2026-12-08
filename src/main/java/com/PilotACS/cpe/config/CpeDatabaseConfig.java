/**
 * @author: tangsky001
 * @date:   2026年11月15日
 *
 */

package com.PilotACS.cpe.config;

import com.PilotACS.common.log.Logs;
import com.zaxxer.hikari.HikariConfigMXBean;
import com.zaxxer.hikari.HikariDataSource;
import org.springframework.beans.BeansException;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.PlatformTransactionManager;
import org.sqlite.SQLiteConfig;
import org.sqlite.SQLiteDataSource;

import javax.sql.DataSource;
import java.io.File;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;

/** CPE 参数树/机型模板库专用 SQLite 数据源（template.pack）及高并发连接池调优。 */
@Configuration
public class CpeDatabaseConfig {

    private static final int MYSQL_MIN_MAX_POOL = 50;
    private static final int MYSQL_TARGET_MIN_IDLE = 10;

    /**
     * 主 MySQL Hikari 连接池并发调优（不改动 application.yml）：
     * 默认连接数仅 10，在 50 台光猫并发下发与轮询时会迅速排队阻塞；
     * 若未显式配置更高上限，则自动提升至 50（minIdle=10），高配环境变量仍优先保留。
     */
    @Bean
    public static BeanPostProcessor mysqlHikariPoolTuner() {
        return new BeanPostProcessor() {
            @Override
            public Object postProcessAfterInitialization(Object bean, String beanName) throws BeansException {
                if (bean instanceof HikariDataSource ds
                        && !"cpeDataSource".equals(beanName)
                        && !"cpe-sqlite".equals(ds.getPoolName())) {
                    int curMax = ds.getMaximumPoolSize();
                    if (curMax < MYSQL_MIN_MAX_POOL) {
                        if (ds.isRunning()) {
                            HikariConfigMXBean mx = ds.getHikariConfigMXBean();
                            if (mx != null) {
                                mx.setMaximumPoolSize(MYSQL_MIN_MAX_POOL);
                                mx.setMinimumIdle(MYSQL_TARGET_MIN_IDLE);
                            }
                        } else {
                            ds.setMaximumPoolSize(MYSQL_MIN_MAX_POOL);
                            int curIdle = ds.getMinimumIdle();
                            if (curIdle < 0 || curIdle < MYSQL_TARGET_MIN_IDLE || curIdle > MYSQL_MIN_MAX_POOL) {
                                ds.setMinimumIdle(MYSQL_TARGET_MIN_IDLE);
                            }
                        }
                        Logs.info(Logs.Module.CPE, "主库连接池并发上限已提升",
                                "连接池", ds.getPoolName() == null ? beanName : ds.getPoolName(),
                                "原上限", curMax <= 0 ? 10 : curMax, "新上限", MYSQL_MIN_MAX_POOL);
                    }
                }
                return bean;
            }
        };
    }

    /** CPE SQLite 数据源 Bean */
    @Bean(destroyMethod = "close")
    public DataSource cpeDataSource(CpeProperties props) {
        File file = resolveDatabaseFile(props);
        SQLiteConfig config = new SQLiteConfig();
        config.setJournalMode(SQLiteConfig.JournalMode.WAL);
        // WAL 模式下 synchronous=NORMAL 兼顾进程崩溃安全与 10x+ 写入吞吐，避免 50 台并发下发时每事务磁盘 fsync 串行阻塞
        config.setSynchronous(SQLiteConfig.SynchronousMode.NORMAL);
        config.setTempStore(SQLiteConfig.TempStore.MEMORY);
        config.setCacheSize(-32000);
        config.setBusyTimeout(15000);
        SQLiteDataSource ds = new SQLiteDataSource(config);
        ds.setUrl("jdbc:sqlite:" + file.getAbsolutePath());

        HikariDataSource hikari = new HikariDataSource();
        hikari.setDataSource(ds);
        // WAL + busyTimeout 下允许多连接并发读（16 连接满足 50+ 台并发读取），写操作由 CpeStore 内写锁串行化以避免 SQLITE_BUSY
        hikari.setMaximumPoolSize(16);
        hikari.setMinimumIdle(4);
        hikari.setPoolName("cpe-sqlite");
        Logs.info(Logs.Module.CPE, "SQLite 参数树/模板库就绪", "文件", file.getAbsolutePath());
        return hikari;
    }

    @Bean
    public JdbcTemplate cpeJdbcTemplate(@Qualifier("cpeDataSource") DataSource cpeDataSource) {
        return new JdbcTemplate(cpeDataSource);
    }

    @Bean
    public PlatformTransactionManager cpeTxManager(@Qualifier("cpeDataSource") DataSource cpeDataSource) {
        return new DataSourceTransactionManager(cpeDataSource);
    }

    /** CPE 事务模板 Bean */
    @Bean
    public org.springframework.transaction.support.TransactionTemplate cpeTxTemplate(
            @Qualifier("cpeTxManager") PlatformTransactionManager cpeTxManager) {
        return new org.springframework.transaction.support.TransactionTemplate(cpeTxManager);
    }

    /** 库文件不存在时从 classpath 释放一份 */
    private File resolveDatabaseFile(CpeProperties props) {
        File file = new File(props.getSqlitePath());
        if (file.exists()) {
            return file;
        }
        try {
            if (file.getParentFile() != null) {
                file.getParentFile().mkdirs();
            }
            ClassPathResource resource = new ClassPathResource("data/template.pack");
            if (resource.exists()) {
                try (InputStream in = resource.getInputStream()) {
                    Files.copy(in, file.toPath(), StandardCopyOption.REPLACE_EXISTING);
                }
                Logs.info(Logs.Module.CPE, "内置模板库已释放到运行目录",
                        "来源", "classpath:data/template.pack", "目标", file.getAbsolutePath());
            } else {
                Logs.info(Logs.Module.CPE, "包内未内置 template.pack，启动时新建空库",
                        "文件", file.getAbsolutePath());
            }
        } catch (Exception e) {
            throw new IllegalStateException("template.pack 释放失败: " + file.getAbsolutePath(), e);
        }
        return file;
    }
}
