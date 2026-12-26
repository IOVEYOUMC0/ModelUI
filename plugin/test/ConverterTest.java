package lab.modelui;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/** Filesystem and hashing checks for generated artifact publication. */
public final class ConverterTest {
    private static int checks;

    public static void main(String[] args) throws Exception {
        Path root = Files.createTempDirectory(Path.of("build"), "converter-check-");
        Path published = root.resolve("generated");
        try {
            Path first = root.resolve(".converter-first");
            artifacts(first, "first");
            ArtifactStore.install(first, published);
            check(Files.readString(published.resolve("models.tsv")).equals("first"), "first install");

            PackPublisher.Published one = PackPublisher.hash(published.resolve("ModelUI-Lab.zip"));
            PackPublisher.Published two = PackPublisher.hash(published.resolve("ModelUI-Lab.zip"));
            check(one.hash().length == 32 && java.util.Arrays.equals(one.hash(), two.hash()) && one.id().equals(two.id()),
                "stable resource-pack hash");

            Path second = root.resolve(".converter-second");
            artifacts(second, "second");
            ArtifactStore.install(second, published);
            check(Files.readString(published.resolve("models.tsv")).equals("second"), "replacement install");
            check(Files.notExists(second), "staging was moved");

            Path invalid = root.resolve(".converter-invalid");
            Files.createDirectories(invalid);
            Files.writeString(invalid.resolve("models.tsv"), "bad", StandardCharsets.UTF_8);
            try {
                ArtifactStore.install(invalid, published);
                check(false, "accepted an incomplete converter result");
            } catch (java.io.IOException expected) {
                ++checks;
            }
            check(Files.readString(published.resolve("models.tsv")).equals("second"), "failed install keeps current pack");
            ArtifactStore.deleteTree(invalid, root);
            check(Files.notExists(invalid), "failed staging cleanup");
        } finally {
            ArtifactStore.deleteTree(root, root.getParent());
        }
        System.out.println("Converter pipeline: " + checks + " checks");
    }

    private static void artifacts(Path directory, String marker) throws Exception {
        Files.createDirectories(directory);
        Files.writeString(directory.resolve("models.tsv"), marker, StandardCharsets.UTF_8);
        Files.writeString(directory.resolve("models-report.json"), "[]", StandardCharsets.UTF_8);
        for (String name : new String[]{"ModelUI-Lab.zip", "ModelUI-Lab-module.zip"}) {
            try (ZipOutputStream archive = new ZipOutputStream(Files.newOutputStream(directory.resolve(name)))) {
                archive.putNextEntry(new ZipEntry("marker.txt"));
                archive.write(marker.getBytes(StandardCharsets.UTF_8));
                archive.closeEntry();
            }
        }
    }

    private static void check(boolean value, String label) {
        if (!value) throw new AssertionError(label);
        ++checks;
    }
}
