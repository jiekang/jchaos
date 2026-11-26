package jchaos.store;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/** {@code V1__schema.sql} is the DDL of architecture 14.1, character for character. */
class SchemaMigrationTest {

    @Test
    void theMigrationIsTheDdlOfTheDocument() throws IOException {
        String doc = Files.readString(Path.of("../docs/architecture/data-formats.md"));
        Matcher block = Pattern.compile("## 14\\.1 .*?```sql\\n(.*?)```", Pattern.DOTALL).matcher(doc);
        assertThat(block.find()).isTrue();

        String migration = Files.readString(Path.of("src/main/resources/db/migration/V1__schema.sql"));
        String body = migration.substring(migration.indexOf('\n') + 1);

        assertThat(body).isEqualTo(block.group(1));
    }
}
