package lab.modelui;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.ZipEntry;
import lab.modelui.api.PackState;
import org.bukkit.event.player.PlayerResourcePackStatusEvent.Status;
import java.util.zip.ZipOutputStream;

/** Filesystem and hashing checks for generated artifact publication. */
public final class ConverterTest {
    private static int checks;

    public static void main(String[] args) throws Exception {
        Path root = Files.createTempDirectory(Path.of("build"), "converter-check-");
        Path published = root.resolve("generated");
        try {
            checkFlight(root);
            checkDisableDuringBuild(root);
            checkJavaBuild(root);
            Path first = root.resolve(".converter-first");
            artifacts(first, "first");
            ArtifactStore.install(first, published, () -> {});
            check(Files.readString(published.resolve("models.tsv")).equals("first"), "first install");

            PackPublisher.Published one = PackPublisher.hash(published.resolve("ModelUI-Lab.zip"));
            PackPublisher.Published two = PackPublisher.hash(published.resolve("ModelUI-Lab.zip"));
            check(one.hash().matches("[0-9a-f]{40}") && one.equals(two),
                "stable resource-pack hash");

            var request = PackPublisher.prepare(one, "https://example.org/models.zip", "Test", false);
            var next = PackPublisher.prepare(one, "https://example.org/models.zip", "Test", false);
            check(!request.request().replace() && !request.id().equals(next.id()), "stack, fresh deployment id");
            check(PackPublisher.transition(next, PackState.SENT, request.id(), Status.SUCCESSFULLY_LOADED) == PackState.SENT,
                "late success ignored");
            check(PackPublisher.transition(next, PackState.SENT, next.id(), Status.ACCEPTED) == PackState.DOWNLOADING,
                "download started");
            check(PackPublisher.transition(next, PackState.DOWNLOADED, next.id(), Status.SUCCESSFULLY_LOADED) == PackState.LOADED,
                "success opens gate");
            check(PackPublisher.transition(next, PackState.DECLINED, next.id(), Status.SUCCESSFULLY_LOADED) == PackState.DECLINED,
                "decline terminal");
            check(PackPublisher.transition(next, PackState.DOWNLOADED, next.id(), Status.FAILED_RELOAD) == PackState.FAILED,
                "reload failure terminal");

            Path second = root.resolve(".converter-second");
            artifacts(second, "second");
            try {
                ArtifactStore.install(second, published, () -> { throw new IllegalStateException("registration"); });
                check(false, "accepted failed runtime");
            } catch (IllegalStateException expected) { ++checks; }
            check(Files.readString(published.resolve("models.tsv")).equals("first"), "rollback restored old catalog");
            Path backup = ArtifactStore.install(second, published, () -> {});
            check(Files.readString(backup.resolve("models.tsv")).equals("first"), "backup survives commit");
            check(Files.readString(published.resolve("models.tsv")).equals("second"), "replacement install");
            check(Files.notExists(second), "staging was moved");

            Path invalid = root.resolve(".converter-invalid");
            Files.createDirectories(invalid);
            Files.writeString(invalid.resolve("models.tsv"), "bad", StandardCharsets.UTF_8);
            try {
                ArtifactStore.validate(invalid);
                check(false, "accepted an incomplete converter result");
            } catch (java.io.IOException expected) {
                ++checks;
            }
            check(Files.readString(published.resolve("models.tsv")).equals("second"), "failed install keeps current pack");
            try {
                Catalog.strict(invalid.resolve("models.tsv"));
                check(false, "fallback catalog accepted");
            } catch (java.io.IOException expected) { ++checks; }
            Path corrupt = root.resolve("corrupt.zip");
            byte[] bytes = Files.readAllBytes(published.resolve(ArtifactStore.PACK));
            for (int i = 0; i < bytes.length - 16; i++) {
                if (bytes[i] == 80 && bytes[i+1] == 75 && bytes[i+2] == 1 && bytes[i+3] == 2) {
                    bytes[i+16] ^= 1;
                    break;
                }
            }
            Files.write(corrupt, bytes);
            try (var zip = new java.util.zip.ZipFile(corrupt.toFile())) {
                ArtifactStore.verify(zip);
                check(false, "bad CRC accepted");
            } catch (java.io.IOException expected) { ++checks; }
            Path abc = root.resolve("abc");
            Files.write(abc, new byte[65537]);
            check(ModelUIStorage.defer(abc), "large startup catalog deferred");
            Files.writeString(abc, "abc");
            check(!ModelUIStorage.defer(abc), "small startup catalog");
            check(PackPublisher.hash(abc).hash().equals("a9993e364706816aba3e25717850c26c9cd0d89d"), "SHA-1 vector");
            ArtifactStore.deleteTree(invalid, root);
            check(Files.notExists(invalid), "failed staging cleanup");
        } finally {
            ArtifactStore.deleteTree(root, root.getParent());
        }
        System.out.println("Converter pipeline: " + checks + " checks");
    }

    private static void checkDisableDuringBuild(Path root) throws Exception {
        Path stage=Files.createDirectory(root.resolve(".converter-active"));
        var ready=new java.util.concurrent.CountDownLatch(1);
        var finished=new java.util.concurrent.CountDownLatch(1);
        var queue=new java.util.concurrent.LinkedBlockingQueue<Runnable>();
        var converter=new ConverterService(root,queue::add);
        converter.submit(stage,()->{
            try {
                Files.writeString(stage.resolve("partial"),"staging");
                ready.countDown();
                Thread.sleep(30000);
                throw new AssertionError("Worker was not interrupted");
            } finally { finished.countDown(); }
        },r->{ throw new AssertionError("Callback after disable"); });
        check(ready.await(5,java.util.concurrent.TimeUnit.SECONDS),"worker started");
        converter.close();
        check(finished.await(5,java.util.concurrent.TimeUnit.SECONDS),"worker interrupted");
        for(int i=0;i<200 && Files.exists(stage);i++) Thread.sleep(10);
        check(queue.isEmpty() && Files.notExists(stage),"active stage cleaned");
    }

    private static void checkFlight(Path root) throws Exception {
        var queue = new java.util.concurrent.LinkedBlockingQueue<Runnable>();
        var converter = new ConverterService(root, queue::add);
        var called = new java.util.concurrent.atomic.AtomicInteger();
        var catalog = Catalog.load(root.resolve("missing"), ignored -> {});
        var build = ArtifactStore.Build.local(catalog);
        Runnable reject = () -> converter.submit(null, () -> build, r -> check(r.error() != null, "overlapping request"));
        try {
            converter.submit(null, () -> build, r -> {
                check(r.build() == build, "delivered validated result");
                reject.run();
                called.incrementAndGet();
            });
            Runnable pending = queue.poll(5, java.util.concurrent.TimeUnit.SECONDS);
            check(pending != null && called.get() == 0, "callback pending");
            reject.run();
            pending.run();
            check(called.get() == 1, "callback delivered once");
            Path stage = Files.createDirectory(root.resolve(".converter-pending"));
            converter.submit(stage, () -> build, r -> called.incrementAndGet());
            pending = queue.poll(5, java.util.concurrent.TimeUnit.SECONDS);
            converter.close();
            pending.run();
            for (int i = 0; i < 100 && Files.exists(stage); i++) Thread.sleep(10);
            check(called.get() == 1 && Files.notExists(stage), "disable cancels callback and removes staging");
        } finally { converter.close(); }
    }

    private static void checkJavaBuild(Path root) throws Exception {
        var queue = new java.util.concurrent.LinkedBlockingQueue<Runnable>();
        var converter = new ConverterService(root, queue::add);
        Path staging = root.resolve(".converter-java");
        var delivered = new java.util.concurrent.atomic.AtomicReference<ConverterService.Result>();
        try {
            converter.submit(staging, () -> {
                var result = lab.modelui.pack.PackBuilder.build(Path.of(".").toAbsolutePath().normalize(),
                        staging, new lab.modelui.pack.PackBuilder.Options(1, 900,
                                java.time.Duration.ofSeconds(90), 256L << 20, null), null);
                check(result.models().size() == 3 && result.outfits() == 2, "embedded Java builder");
                Path fixture = staging;
                Path invalid = Files.createDirectory(root.resolve(".mixed-generation"));
                var valid = ArtifactStore.validate(fixture);
                valid.checkUnchanged(fixture);
                check(valid.details().size() == valid.catalog().size(), "real Java receipt and archive");
                for (String name : ArtifactStore.ARTIFACTS)
                    Files.copy(fixture.resolve(name), invalid.resolve(name), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                Files.copy(fixture.resolve("build.json"), invalid.resolve("build.json"));
                Files.writeString(invalid.resolve("models.tsv"), "# stale", java.nio.file.StandardOpenOption.APPEND);
                try {
                    ArtifactStore.validate(invalid);
                    check(false, "mixed generations accepted");
                } catch (java.io.IOException expected) { ++checks; }
                return valid;
            }, delivered::set);
            Runnable callback = queue.poll(20, java.util.concurrent.TimeUnit.SECONDS);
            check(callback != null, "Java build callback scheduled");
            callback.run();
            check(delivered.get() != null && delivered.get().error() == null
                    && delivered.get().build().details().size() == 3, "Java builder result passed strict artifact validation");
        } finally {
            converter.close();
        }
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
