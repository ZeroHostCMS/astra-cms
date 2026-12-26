package io.astra.server;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** An app knows the platform by its public contract only, and no other app. */
class AppBoundaryTest {

    private static final Path APPS = Path.of("../astra-apps");
    private static final Pattern NAME = Pattern.compile("\\bio\\.astra\\.(?!spi\\b)[a-z]\\w*(\\.[a-z]\\w*)*");
    private static final Pattern PACKAGE = Pattern.compile("(?m)^package ([\\w.]+);");
    private static final Pattern DEPENDENCY = Pattern.compile("<dependency>\\s*<groupId>io\\.astra</groupId>\\s*<artifactId>([\\w-]+)</artifactId>");

    @Test
    void appsUseNothingOfThePlatformButItsPublicContract() throws IOException {
        List<String> wrong = new ArrayList<>();
        int sources = 0;
        try (Stream<Path> files = Files.walk(APPS)) {
            for (Path file : files.filter(f -> !f.toString().contains("/target/")).toList()) {
                if (file.toString().endsWith(".java") && file.toString().contains("/src/main/")) {
                    sources++;
                    String text = Files.readString(file).replaceAll("\"[^\"\\n]*\"", "\"\"");   // the id of an app is a text such as io.astra.pos
                    Matcher own = PACKAGE.matcher(text);
                    assertTrue(own.find(), file.toString());
                    String[] parts = own.group(1).split("\\.");
                    String app = parts[0].equals("io") && parts.length > 3 ? String.join(".", List.of(parts).subList(0, 4)) : "none of the platform's";
                    for (Matcher used = NAME.matcher(text); used.find(); ) {
                        if (!(used.group() + ".").startsWith(app + ".")) wrong.add(file + ": " + used.group());
                    }
                } else if (file.endsWith("pom.xml")) {
                    for (Matcher used = DEPENDENCY.matcher(Files.readString(file)); used.find(); ) {
                        if (!List.of("astra-spi", "astra-bom").contains(used.group(1))) wrong.add(file + ": " + used.group(1));
                    }
                }
            }
        }
        assertEquals(List.of(), wrong);
        assertTrue(sources > 100, sources + " sources");
    }
}
