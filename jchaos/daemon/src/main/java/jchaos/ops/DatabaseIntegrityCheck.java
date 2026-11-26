package jchaos.ops;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import jchaos.config.JchaosConfig;
import jchaos.store.ReadOnlyState;
import jchaos.store.StoreBeans;
import jchaos.store.StoreException;

/** {@code PRAGMA integrity_check} on {@code state.db}, read-only (architecture 3.4.3 step 2, 10.2). */
@ApplicationScoped
public class DatabaseIntegrityCheck implements DoctorCheck {

    private final JchaosConfig config;

    @Inject
    public DatabaseIntegrityCheck(JchaosConfig config) {
        this.config = config;
    }

    @Override
    public String name() {
        return "database integrity";
    }

    @Override
    public Result run() {
        Path database = config.home().resolve(StoreBeans.DATABASE_FILE);
        if (!Files.isRegularFile(database)) {
            return Result.skipped("no database yet at " + database);
        }
        try (ReadOnlyState state = ReadOnlyState.open(database)) {
            List<String> problems = state.integrityProblems();
            return problems.isEmpty()
                    ? Result.pass("integrity_check ok")
                    : Result.fail(problems.size() + " problem(s), first: " + problems.get(0));
        } catch (StoreException e) {
            return Result.fail("cannot read the database: " + e.getMessage());
        }
    }
}
