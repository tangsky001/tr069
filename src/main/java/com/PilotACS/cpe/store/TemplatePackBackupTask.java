package com.PilotACS.cpe.store;

import com.PilotACS.common.log.Logs;
import com.PilotACS.cpe.config.CpeProperties;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.stream.Stream;

/** 定时在线备份 template.pack（机型库/参数树）：VACUUM INTO 生成一致性快照，不停服务，按保留天数清理旧备份 */
@Component
public class TemplatePackBackupTask {

    static final String PREFIX = "template.pack.";
    static final String SUFFIX = ".bak";
    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");

    private final JdbcTemplate jdbc;
    private final CpeProperties props;

    public TemplatePackBackupTask(@Qualifier("cpeJdbcTemplate") JdbcTemplate jdbc, CpeProperties props) {
        this.jdbc = jdbc;
        this.props = props;
    }

    @Scheduled(cron = "${acs.cpe.backup-cron:0 30 3 * * *}")
    public void scheduledBackup() {
        try {
            Path file = backupNow(LocalDateTime.now());
            Logs.info(Logs.Module.CPE, "template.pack 定时备份完成", "文件", file);
        } catch (RuntimeException | IOException e) {
            Logs.error(Logs.Module.CPE, "template.pack 定时备份失败", e);
        }
    }

    /** 生成一份备份并清理超期备份，返回备份文件路径 */
    Path backupNow(LocalDateTime now) throws IOException {
        String main = jdbc.query("PRAGMA database_list", rs -> {
            while (rs.next()) {
                if ("main".equals(rs.getString("name"))) {
                    return rs.getString("file");
                }
            }
            return null;
        });
        if (main == null || main.isBlank()) {
            throw new IllegalStateException("无法定位 template.pack 文件（内存库或未打开）");
        }
        Path dir = Path.of(main).toAbsolutePath().getParent().resolve("backup");
        Files.createDirectories(dir);
        Path target = dir.resolve(PREFIX + now.format(STAMP) + SUFFIX);
        jdbc.execute("VACUUM INTO '" + target.toString().replace("'", "''") + "'");
        prune(dir, now);
        return target;
    }

    private void prune(Path dir, LocalDateTime now) throws IOException {
        int days = props.getBackupRetainDays();
        if (days <= 0) {
            return;
        }
        String oldest = PREFIX + now.minusDays(days).format(STAMP) + SUFFIX;
        List<Path> expired;
        try (Stream<Path> files = Files.list(dir)) {
            expired = files.filter(f -> {
                String n = f.getFileName().toString();
                return n.startsWith(PREFIX) && n.endsWith(SUFFIX) && n.compareTo(oldest) < 0;
            }).toList();
        }
        for (Path f : expired) {
            Files.delete(f);
        }
    }
}
