import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * Prints the report files PMD just wrote for one module. PMD itself prints nothing about them,
 * and with mvn -q nothing at all. Run by Maven right after pmd:pmd in each module, as a source
 * file (no compiling needed):
 *
 *   mvn -q -pl sim-pekko,sim-vthreads pmd:pmd exec:exec@pmd-reports
 *
 * The argument is the module's target directory.
 */
class PmdReports {

    public static void main(String[] args) {
        Path target = Path.of(args[0]);
        for (Path report : List.of(target.resolve("pmd.xml"), target.resolve("reports").resolve("pmd.html"))) {
            if (Files.exists(report)) {
                System.out.println("Wrote " + report);
            }
        }
    }
}
