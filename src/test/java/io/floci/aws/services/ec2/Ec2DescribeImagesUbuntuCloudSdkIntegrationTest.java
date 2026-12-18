package io.floci.aws.services.ec2;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.Filter;
import software.amazon.awssdk.services.ec2.model.Image;

import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;

@QuarkusTest
class Ec2DescribeImagesUbuntuCloudSdkIntegrationTest {

    @ParameterizedTest
    @CsvSource({
        "ubuntu-resolute-26.04, amd64, ami-ubuntu2604-amd64, ami-ubuntu2604-cloud-amd64",
        "ubuntu-noble-24.04, amd64, ami-ubuntu2404-amd64, ami-ubuntu2404-cloud-amd64",
        "ubuntu-resolute-26.04, arm64, ami-ubuntu2604-arm64, ami-ubuntu2604-cloud-arm64",
        "ubuntu-noble-24.04, arm64, ami-ubuntu2404-arm64, ami-ubuntu2404-cloud-arm64"
    })
    void canonicalNamePatternReturnsPlainAndCloudImages(String release, String arch, String plainId, String cloudId) {
        try (Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), "test", Region.US_EAST_1)) {
            Set<String> ids = ec2.describeImages(r -> r.owners("099720109477")
                    .filters(Filter.builder().name("name")
                            .values("ubuntu/images/hvm-ssd-gp3/" + release + "-" + arch + "-server-*").build()))
                    .images().stream().map(Image::imageId).collect(Collectors.toSet());
            assertEquals(Set.of(plainId, cloudId), ids);
        }
    }
}
