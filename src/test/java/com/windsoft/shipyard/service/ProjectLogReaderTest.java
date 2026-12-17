package com.windsoft.shipyard.service;

import com.windsoft.shipyard.dto.ProjectLogQuery;
import com.windsoft.shipyard.dto.ProjectLogPage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;
import java.nio.file.Files;
import java.nio.charset.StandardCharsets;
import static org.junit.jupiter.api.Assertions.*;

/**
 * @author xiesong
 * @date 2026-11-19
 * @description 时间日志解析、快照分页、轮转防护及覆盖范围回归
 */
class ProjectLogReaderTest {
    @TempDir Path directory;
    private final ProjectLogReader reader = new ProjectLogReader();
    private ProjectLogQuery query() {
        ProjectLogQuery q = new ProjectLogQuery(); q.setSince("2026-11-19T10:00:00+08:00");
        q.setUntil("2026-11-19T11:00:00+08:00"); return q;
    }
    private Path log(String content) throws Exception {
        return Files.write(directory.resolve("service.log"),content.getBytes(StandardCharsets.UTF_8));
    }
    @Test void timezoneAndStackTracesRespectExclusiveEnd() throws Exception {
        Path file = log("orphan\n2026-11-19 09:59:59 INFO old\n2026-11-19 10:00:00,123 ERROR 中文\n at service.run(Main.java:1)\n2026-11-19T02:30:00Z WARN retry\n2026-11-19 11:00:00 INFO excluded\n");
        ProjectLogPage page = reader.file(file.toString(),"1",query());
        assertEquals(3,page.getLines().size()); assertEquals(1,page.getUnparsedLines());
        assertEquals("2026-11-19T02:00:00.123Z",page.getLines().get(0).getTimestamp());
        assertTrue(page.getLines().get(1).isContinuation()); assertTrue(page.getLines().get(0).getContent().contains("中文"));
        assertNull(page.getNextCursor()); assertFalse(page.isTruncated());
    }
    @Test void cursorKeepsInheritedTimeAndFixedSnapshotDespiteAppend() throws Exception {
        Path file=log("2026-11-19 10:00:00 ERROR failure\n stack one\n stack two\n");
        ProjectLogQuery q=query();q.setLimit(1);
        ProjectLogPage a=reader.file(file.toString(),"1",q);assertNotNull(a.getNextCursor());
        Files.write(file,"2026-11-19 10:10:00 INFO appended\n".getBytes(StandardCharsets.UTF_8),java.nio.file.StandardOpenOption.APPEND);
        q.setCursor(a.getNextCursor());ProjectLogPage b=reader.file(file.toString(),"1",q);
        assertEquals(" stack one",b.getLines().get(0).getContent()); assertTrue(b.getLines().get(0).isContinuation());
        q.setCursor(b.getNextCursor());ProjectLogPage c=reader.file(file.toString(),"1",q);
        assertEquals(" stack two",c.getLines().get(0).getContent());assertNull(c.getNextCursor());
    }
    @Test void rejectsTamperingCrossProjectAndTruncate() throws Exception {
        Path file=log("2026-11-19 10:00:00 ERROR first\n next\n");ProjectLogQuery q=query();q.setLimit(1);
        String cursor=reader.file(file.toString(),"1",q).getNextCursor();q.setCursor(cursor);
        assertThrows(IllegalArgumentException.class,()->reader.file(file.toString(),"2",q));
        q.setCursor(cursor+"x");assertThrows(IllegalArgumentException.class,()->reader.file(file.toString(),"1",q));
        q.setCursor(cursor);Files.write(file,new byte[0]);assertThrows(IllegalArgumentException.class,()->reader.file(file.toString(),"1",q));
    }
    @Test void invalidTimesCannotSilentlyBecomeHealthy() throws Exception {
        ProjectLogQuery noOffset=query();noOffset.setSince("2026-11-19T10:00:00");assertThrows(IllegalArgumentException.class,()->reader.validate(noOffset));
        ProjectLogQuery longQuery=query();longQuery.setUntil("2026-11-29T10:00:00+08:00");assertThrows(IllegalArgumentException.class,()->reader.validate(longQuery));
        ProjectLogQuery badZone=query();badZone.setTimezone("not/a/zone");assertThrows(IllegalArgumentException.class,()->reader.validate(badZone));
        Path file=log("2026-11-19 10:00:00 INFO ok\n2026-99-19 10:00:00 ERROR invalid date\n orphan\n");
        ProjectLogPage page=reader.file(file.toString(),"1",query()); assertEquals(1,page.getLines().size());assertEquals(2,page.getUnparsedLines());
    }
    @Test void oversizedLineIsExplicitlyTruncated() throws Exception {
        StringBuilder text=new StringBuilder("2026-11-19 10:00:00 ERROR ");for(int i=0;i<20000;i++){text.append('x');}
        ProjectLogPage page=reader.file(log(text+"\n").toString(),"1",query());
        assertTrue(page.isTruncated());assertTrue(page.getLines().get(0).isTruncated());
    }
    @Test void containerOverflowRequiresNarrowerWindowNotInvalidTempCursor() {
        StringBuilder output=new StringBuilder();for(int i=0;i<501;i++){output.append("2026-11-19T02:00:00Z INFO line\n");}
        ProjectLogPage page=reader.text(output.toString(),"container",query());
        assertEquals("CONTAINER",page.getSource());assertTrue(page.isTruncated());assertNull(page.getNextCursor());assertFalse(page.getWarnings().isEmpty());
    }

    @Test void boundedScanReturnsCursorEvenWhenFirstPageHasNoMatchingLines() throws Exception {
        StringBuilder text=new StringBuilder("2026-11-19 09:00:00 INFO old\n");
        StringBuilder line=new StringBuilder();for(int i=0;i<1023;i++){line.append('x');}line.append('\n');
        for(int i=0;i<8300;i++){text.append(line);}
        text.append("2026-11-19 10:05:00 ERROR evidence\n");
        Path file=log(text.toString());ProjectLogQuery q=query();
        ProjectLogPage first=reader.file(file.toString(),"1",q);assertTrue(first.getLines().isEmpty());
        assertNotNull(first.getNextCursor());assertTrue(first.getScannedBytes()<=8*1024*1024);
        q.setCursor(first.getNextCursor());ProjectLogPage second=reader.file(file.toString(),"1",q);
        assertEquals(1,second.getLines().size());assertNull(second.getNextCursor());
    }
    @Test void daylightSavingOverlapIsExcludedRatherThanGuessingAnOffset() throws Exception {
        ProjectLogQuery q=query();q.setSince("2026-11-01T00:00:00-04:00");q.setUntil("2026-11-01T03:00:00-05:00");
        q.setTimezone("America/New_York");
        Path file=log("2026-11-01 01:30:00 ERROR ambiguous\n2026-11-01T01:30:00-04:00 ERROR explicit\n");
        ProjectLogPage page=reader.file(file.toString(),"1",q);
        assertEquals(1,page.getLines().size());assertEquals(1,page.getUnparsedLines());
    }
}
