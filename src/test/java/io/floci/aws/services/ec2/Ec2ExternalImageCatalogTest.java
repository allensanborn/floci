package io.floci.aws.services.ec2;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class Ec2ExternalImageCatalogTest {
    @TempDir
    Path directory;

    @Test
    void externalCatalogSelectsLocalSystemdImageWithoutChangingBundledCatalog() throws Exception {
        Path catalog = directory.resolve("images.yaml");
        Files.writeString(catalog, """
                defaultDockerImage: example/base:1
                images:
                  - imageId: ami-local-worker
                    aliases: [ami-worker-alias]
                    dockerImage: example/worker:1
                    name: local-worker
                    description: local worker
                    architecture: arm64
                    creationDate: '2025-11-05T00:00:00.000Z'
                    guestRuntime: systemd
                """);
        Ec2ImageCatalog external = new Ec2ImageCatalog(catalog);
        assertEquals("example/worker:1", external.findByIdOrAlias("ami-worker-alias").orElseThrow().dockerImage);
        assertEquals("systemd", external.findByIdOrAlias("ami-local-worker").orElseThrow().guestRuntime);
        assertEquals("example/base:1", external.defaultDockerImage());
        assertTrue(new Ec2ImageCatalog().findByIdOrAlias("ami-amazonlinux2023").isPresent());
        assertTrue(new Ec2ImageCatalog().findByIdOrAlias("ami-local-worker").isEmpty());
    }

    @Test
    void i386CatalogImageLaunchesOnTheLinux386Platform() throws Exception {
        Path catalog = directory.resolve("i386.yaml");
        Files.writeString(catalog, """
                defaultDockerImage: example/base:1
                images:
                  - imageId: ami-local-i386
                    dockerImage: i386/alpine:3
                    name: local-i386
                    description: local i386
                    architecture: i386
                    creationDate: 2025-11-05T00:00:00.000Z
                """);
        AmiImageResolver resolver = new AmiImageResolver(new Ec2ImageCatalog(catalog));
        assertEquals("linux/386", resolver.resolveImage("ami-local-i386").dockerPlatform());
    }

    @Test
    void kubeletRegistrationIsAnExplicitImageCapability() {
        Ec2ImageCatalog catalog = new Ec2ImageCatalog(Path.of("src/test/resources/ec2/kubelet-image-catalog.yaml"));
        assertEquals(Boolean.TRUE, catalog.findByIdOrAlias("ami-kubelet-worker").orElseThrow().kubeletRegistersNode);
        assertEquals(Boolean.TRUE, catalog.findByIdOrAlias("ami-kubelet-alias").orElseThrow().kubeletRegistersNode);
        assertNull(catalog.findByIdOrAlias("ami-systemd-guest").orElseThrow().kubeletRegistersNode);
        assertEquals(Boolean.FALSE, catalog.findByIdOrAlias("ami-simulated-worker").orElseThrow().kubeletRegistersNode);
        assertTrue(new Ec2ImageCatalog().images().stream().noneMatch(image -> Boolean.TRUE.equals(image.kubeletRegistersNode)));
    }

    @Test
    void missingOrInvalidFileFailsInsteadOfSilentlyUsingBundledImages() throws Exception {
        assertThrows(IllegalStateException.class,
                () -> new Ec2ImageCatalog(directory.resolve("missing.yaml")).images());
        Path invalid = directory.resolve("invalid.yaml");
        Files.writeString(invalid, "images: [not-valid");
        assertThrows(IllegalStateException.class, () -> new Ec2ImageCatalog(invalid).images());
    }

    private Path overlay(String yaml) throws Exception {
        Path file = directory.resolve("overlay.yaml");
        Files.writeString(file, yaml);
        return file;
    }

    @Test
    void overlayAddsImageAlongsideBundledOnes() throws Exception {
        Ec2ImageCatalog bundled = new Ec2ImageCatalog();
        Ec2ImageCatalog merged = new Ec2ImageCatalog(null, overlay("""
                images:
                  - imageId: ami-overlay
                    aliases: [ami-overlay-alias]
                    dockerImage: example/overlay:1
                    name: overlay
                    description: overlay
                    architecture: x86_64
                    creationDate: '2026-01-01T00:00:00.000Z'
                """));
        assertEquals(bundled.images().size() + 1, merged.images().size());
        assertEquals("example/overlay:1", merged.findByIdOrAlias("ami-overlay-alias").orElseThrow().dockerImage);
        assertTrue(merged.findByIdOrAlias("ami-ubuntu2204").isPresent());
        assertEquals(bundled.defaultDockerImage(), merged.defaultDockerImage());
    }

    @Test
    void overlayEntryWithSameImageIdReplacesBundledEntryAndCanOverrideDefault() throws Exception {
        Ec2ImageCatalog bundled = new Ec2ImageCatalog();
        Ec2ImageCatalog merged = new Ec2ImageCatalog(null, overlay("""
                defaultDockerImage: example/base:2
                images:
                  - imageId: ami-ubuntu2204
                    dockerImage: example/ubuntu-with-packages:1
                    name: custom-ubuntu
                    description: custom
                    architecture: x86_64
                    creationDate: '2026-01-01T00:00:00.000Z'
                """));
        assertEquals(bundled.images().size(), merged.images().size());
        assertEquals("example/ubuntu-with-packages:1", merged.findByIdOrAlias("ami-ubuntu2204").orElseThrow().dockerImage);
        assertEquals("custom-ubuntu", merged.findByIdOrAlias("ami-ubuntu2204").orElseThrow().name);
        assertEquals("example/base:2", merged.defaultDockerImage());
    }

    @Test
    void overlayAliasCollidingWithAnotherImageFailsAndBadOverlayFileFails() throws Exception {
        Ec2ImageCatalog colliding = new Ec2ImageCatalog(null, overlay("""
                images:
                  - imageId: ami-overlay
                    aliases: [ami-ubuntu2204]
                    dockerImage: example/overlay:1
                    name: overlay
                    description: overlay
                    architecture: x86_64
                    creationDate: '2026-01-01T00:00:00.000Z'
                """));
        assertThrows(IllegalStateException.class, colliding::images);
        assertThrows(IllegalStateException.class,
                () -> new Ec2ImageCatalog(null, directory.resolve("missing.yaml")).images());
        Path invalid = directory.resolve("bad.yaml");
        Files.writeString(invalid, "images: [not-valid");
        assertThrows(IllegalStateException.class, () -> new Ec2ImageCatalog(null, invalid).images());
    }

    @Test
    void overlayLayersOnFileBaseNotOnBundledCatalog() throws Exception {
        Path base = directory.resolve("base.yaml");
        Files.writeString(base, """
                defaultDockerImage: example/base:1
                images:
                  - imageId: ami-file-base
                    dockerImage: example/file-base:1
                    name: file-base
                    description: file base
                    architecture: x86_64
                    creationDate: '2026-01-01T00:00:00.000Z'
                """);
        Ec2ImageCatalog merged = new Ec2ImageCatalog(base, overlay("""
                images:
                  - imageId: ami-file-base
                    dockerImage: example/file-base:2
                    name: file-base
                    description: replaced
                    architecture: x86_64
                    creationDate: '2026-01-01T00:00:00.000Z'
                  - imageId: ami-overlay
                    dockerImage: example/overlay:1
                    name: overlay
                    description: overlay
                    architecture: x86_64
                    creationDate: '2026-01-01T00:00:00.000Z'
                """));
        assertEquals(2, merged.images().size());
        assertEquals("example/file-base:2", merged.findByIdOrAlias("ami-file-base").orElseThrow().dockerImage);
        assertTrue(merged.findByIdOrAlias("ami-overlay").isPresent());
        assertTrue(merged.findByIdOrAlias("ami-ubuntu2204").isEmpty());
        assertEquals("example/base:1", merged.defaultDockerImage());
    }
}
