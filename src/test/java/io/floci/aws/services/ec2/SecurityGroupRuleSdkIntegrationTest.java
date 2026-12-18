package io.floci.aws.services.ec2;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.Ec2Exception;
import software.amazon.awssdk.services.ec2.model.IpPermission;
import software.amazon.awssdk.services.ec2.model.IpRange;
import software.amazon.awssdk.services.ec2.model.RevokeSecurityGroupIngressResponse;
import software.amazon.awssdk.services.ec2.model.SecurityGroupRule;
import software.amazon.awssdk.services.ec2.model.SecurityGroupRuleDescription;
import software.amazon.awssdk.services.ec2.model.SecurityGroupRuleRequest;
import software.amazon.awssdk.services.ec2.model.SecurityGroupRuleUpdate;
import software.amazon.awssdk.services.ec2.model.Tag;
import software.amazon.awssdk.services.ec2.model.TagDescription;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Revoke, description updates and ModifySecurityGroupRules as an EC2 SDK client sees them. */
@QuarkusTest
class SecurityGroupRuleSdkIntegrationTest {

    private static Ec2Client client;
    private static int vpcOctet = 120;

    /** Made on first use: the emulator's endpoint is known only once the first test is running. */
    private static Ec2Client ec2() {
        if (client == null) {
            client = AwsTestClients.create(Ec2Client.builder(), "test", Region.US_EAST_1);
        }
        return client;
    }

    @AfterAll
    static void close() {
        if (client != null) {
            client.close();
        }
    }

    /** A group in its own VPC: only the default VPC forgives a revoke of a rule the group lacks. */
    private static String newGroup() {
        String vpcId = ec2().createVpc(r -> r.cidrBlock("10." + vpcOctet++ + ".0.0/16")).vpc().vpcId();
        return ec2().createSecurityGroup(r -> r.groupName("sg-" + UUID.randomUUID()).description("rules").vpcId(vpcId))
                .groupId();
    }

    private static IpPermission tcp(int port, String cidr, String description) {
        return IpPermission.builder().ipProtocol("tcp").fromPort(port).toPort(port)
                .ipRanges(IpRange.builder().cidrIp(cidr).description(description).build()).build();
    }

    private static List<SecurityGroupRule> rules(String groupId) {
        return ec2().describeSecurityGroupRules(r -> r.filters(f -> f.name("group-id").values(groupId)))
                .securityGroupRules().stream().filter(rule -> !rule.isEgress()).toList();
    }

    private static String errorCode(Runnable call) {
        return assertThrows(Ec2Exception.class, call::run).awsErrorDetails().errorCode();
    }

    @Test
    void revokingOneSourceLeavesTheOtherAndAMissingRuleIsNotFound() {
        String groupId = newGroup();
        ec2().authorizeSecurityGroupIngress(r -> r.groupId(groupId)
                .ipPermissions(tcp(443, "10.1.0.0/16", null), tcp(443, "10.2.0.0/16", null)));

        RevokeSecurityGroupIngressResponse revoked = ec2().revokeSecurityGroupIngress(r -> r.groupId(groupId).ipPermissions(tcp(443, "10.1.0.0/16", null)));

        assertEquals(1, revoked.revokedSecurityGroupRules().size());
        assertEquals(List.of("10.2.0.0/16"), rules(groupId).stream().map(SecurityGroupRule::cidrIpv4).toList());
        assertEquals("InvalidPermission.NotFound", errorCode(() -> ec2().revokeSecurityGroupIngress(
                r -> r.groupId(groupId).ipPermissions(tcp(443, "10.1.0.0/16", null)))));
    }

    @Test
    void revokingARuleIdOfTheOtherDirectionIsRefusedAndTheRuleStays() {
        String groupId = newGroup();
        String egressRuleId = ec2().describeSecurityGroupRules(r -> r.filters(f -> f.name("group-id").values(groupId)))
                .securityGroupRules().stream().filter(SecurityGroupRule::isEgress).findFirst().orElseThrow()
                .securityGroupRuleId();

        Ec2Exception refused = assertThrows(Ec2Exception.class, () -> ec2().revokeSecurityGroupIngress(
                r -> r.groupId(groupId).securityGroupRuleIds(egressRuleId)));

        assertEquals("InvalidParameterValue", refused.awsErrorDetails().errorCode());
        assertEquals("The security group rule ID '" + egressRuleId + "' is an egress rule and may not be specified "
                + "in a revoke-security-group-ingress request.", refused.awsErrorDetails().errorMessage());
        assertEquals(1, ec2().describeSecurityGroupRules(r -> r.securityGroupRuleIds(egressRuleId))
                .securityGroupRules().size());
    }

    @Test
    void anUnknownPermissionLeavesEveryDescriptionUnchanged() {
        String groupId = newGroup();
        ec2().authorizeSecurityGroupIngress(r -> r.groupId(groupId).ipPermissions(tcp(80, "10.1.0.0/16", "first")));

        assertEquals("InvalidPermission.NotFound", errorCode(() -> ec2().updateSecurityGroupRuleDescriptionsIngress(
                r -> r.groupId(groupId).ipPermissions(tcp(80, "10.1.0.0/16", "changed"), tcp(81, "10.9.0.0/16", "x")))));

        assertEquals("first", rules(groupId).getFirst().description());

        ec2().updateSecurityGroupRuleDescriptionsIngress(r -> r.groupId(groupId)
                .ipPermissions(tcp(80, "10.1.0.0/16", "changed")));
        assertEquals("changed", rules(groupId).getFirst().description());
    }

    @Test
    void descriptionsCanBeUpdatedByRuleId() {
        String groupId = newGroup();
        String ruleId = ec2().authorizeSecurityGroupIngress(r -> r.groupId(groupId)
                .ipPermissions(tcp(80, "10.1.0.0/16", "first"))).securityGroupRules().getFirst().securityGroupRuleId();

        ec2().updateSecurityGroupRuleDescriptionsIngress(r -> r.groupId(groupId).securityGroupRuleDescriptions(
                SecurityGroupRuleDescription.builder().securityGroupRuleId(ruleId).description("by id").build()));

        assertEquals("by id", rules(groupId).getFirst().description());
    }

    @Test
    void modifyingARuleReplacesItsPortsAndKeepsItsId() {
        String groupId = newGroup();
        String ruleId = ec2().authorizeSecurityGroupIngress(r -> r.groupId(groupId)
                .ipPermissions(tcp(80, "10.0.0.0/32", null))).securityGroupRules().getFirst().securityGroupRuleId();

        ec2().modifySecurityGroupRules(r -> r.groupId(groupId).securityGroupRules(SecurityGroupRuleUpdate.builder()
                .securityGroupRuleId(ruleId).securityGroupRule(SecurityGroupRuleRequest.builder()
                        .ipProtocol("tcp").fromPort(443).toPort(443).cidrIpv4("10.0.0.0/32")
                        .description("updated-to-443").build()).build()));

        SecurityGroupRule modified = rules(groupId).getFirst();
        assertEquals(ruleId, modified.securityGroupRuleId());
        assertEquals(443, modified.fromPort());
        assertEquals(443, modified.toPort());
        assertEquals("updated-to-443", modified.description());
        // The group's own view moved with the rule.
        IpPermission permission = ec2().describeSecurityGroups(r -> r.groupIds(groupId)).securityGroups().getFirst()
                .ipPermissions().getFirst();
        assertEquals(443, permission.fromPort());
        assertTrue(permission.ipRanges().stream().anyMatch(range -> "10.0.0.0/32".equals(range.cidrIp())));
    }

    @Test
    void modifyingATaggedRuleKeepsItsTags() {
        String groupId = newGroup();
        String ruleId = ec2().authorizeSecurityGroupIngress(r -> r.groupId(groupId)
                .ipPermissions(tcp(80, "10.0.0.0/32", null))).securityGroupRules().getFirst().securityGroupRuleId();
        ec2().createTags(r -> r.resources(ruleId).tags(Tag.builder().key("owner").value("team").build()));

        ec2().modifySecurityGroupRules(r -> r.groupId(groupId).securityGroupRules(SecurityGroupRuleUpdate.builder()
                .securityGroupRuleId(ruleId).securityGroupRule(SecurityGroupRuleRequest.builder()
                        .ipProtocol("tcp").fromPort(443).toPort(443).cidrIpv4("10.0.0.0/32").build()).build()));

        List<String> keys = ec2().describeTags(r -> r.filters(f -> f.name("resource-id").values(ruleId)))
                .tags().stream().map(TagDescription::key).toList();
        assertEquals(List.of("owner"), keys);
        assertEquals(List.of("owner"), rules(groupId).getFirst().tags().stream().map(Tag::key).toList());
    }

    @Test
    void modifyingARuleIntoOneTheGroupHoldsIsADuplicate() {
        String groupId = newGroup();
        ec2().authorizeSecurityGroupIngress(r -> r.groupId(groupId).ipPermissions(tcp(443, "10.1.0.0/16", null)));
        String other = ec2().authorizeSecurityGroupIngress(r -> r.groupId(groupId)
                .ipPermissions(tcp(80, "10.1.0.0/16", null))).securityGroupRules().getFirst().securityGroupRuleId();

        assertEquals("InvalidPermission.Duplicate", errorCode(() -> ec2().modifySecurityGroupRules(
                r -> r.groupId(groupId).securityGroupRules(SecurityGroupRuleUpdate.builder().securityGroupRuleId(other)
                        .securityGroupRule(SecurityGroupRuleRequest.builder().ipProtocol("tcp").fromPort(443)
                                .toPort(443).cidrIpv4("10.1.0.0/16").build()).build()))));

        assertEquals(80, rules(groupId).stream().filter(x -> other.equals(x.securityGroupRuleId())).findFirst()
                .orElseThrow().fromPort());
    }
}
