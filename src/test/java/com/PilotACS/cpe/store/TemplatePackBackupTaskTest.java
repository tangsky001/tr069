package com.PilotACS.cpe.store;

import com.PilotACS.cpe.config.CpeProperties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TemplatePackBackupTaskTest {

    @Test
    void writesConsistentCopyAndPrunesExpiredBackups(@TempDir Path dir) throws Exception {
        Path db = dir.resolve("template.pack");
        SingleConnectionDataSource ds = new SingleConnectionDataSource("jdbc:sqlite:" + db, true);
        JdbcTemplate jdbc = new JdbcTemplate(ds);
        jdbc.execute("CREATE TABLE cpe_model(id INTEGER PRIMARY KEY, name TEXT)");
        jdbc.update("INSERT INTO cpe_model(name) VALUES ('MSG2100E')");

        Path backupDir = dir.resolve("backup");
        Files.createDirectories(backupDir);
        Path old = backupDir.resolve("template.pack.20261101-033000.bak");
        Path recent = backupDir.resolve("template.pack.20261201-033000.bak");
        Path unrelated = backupDir.resolve("notes.txt");
        Files.writeString(old, "x");
        Files.writeString(recent, "x");
        Files.writeString(unrelated, "x");

        CpeProperties props = new CpeProperties();
        props.setBackupRetainDays(14);
        Path out = new TemplatePackBackupTask(jdbc, props).backupNow(LocalDateTime.of(2026, 12, 9, 3, 30));
        ds.destroy();

        assertEquals(backupDir.resolve("template.pack.20261209-033000.bak"), out);
        SingleConnectionDataSource copy = new SingleConnectionDataSource("jdbc:sqlite:" + out, true);
        assertEquals("MSG2100E", new JdbcTemplate(copy).queryForObject("SELECT name FROM cpe_model", String.class));
        copy.destroy();
        assertFalse(Files.exists(old), "超过保留天数的备份应删除");
        assertTrue(Files.exists(recent));
        assertTrue(Files.exists(unrelated), "非备份文件不动");
    }
}
