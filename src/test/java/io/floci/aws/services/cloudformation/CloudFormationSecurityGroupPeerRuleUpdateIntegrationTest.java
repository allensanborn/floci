package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.SecurityGroupRule;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A standalone ingress naming SourceSecurityGroupId without an owner is stored with the caller's
 * account as the owner, so re-provisioning it with only a new description must still recognise the
 * stored rule rather than authorize it again and fail as a duplicate.
 */
@QuarkusTest
class CloudFormationSecurityGroupPeerRuleUpdateIntegrationTest {

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-sg-peer");

    @Test
    void aPeerRuleWithoutAnOwnerSurvivesADescriptionOnlyUpdate() {
        String groupId = CfnStackWaits.output(stack.create(template("v1")), "GroupId");

        stack.update(template("v2"), "UPDATE_COMPLETE");

        List<SecurityGroupRule> peers = stack.client(Ec2Client.builder())
                .describeSecurityGroupRules(r -> r.filters(f -> f.name("group-id").values(groupId)))
                .securityGroupRules().stream().filter(x -> x.referencedGroupInfo() != null && !x.isEgress()).toList();
        assertEquals(1, peers.size());
        assertEquals("v2", peers.getFirst().description());
    }

    private static String template(String version) {
        return """
                {
                  "Resources": {
                    "Vpc": {"Type": "AWS::EC2::VPC", "Properties": {"CidrBlock": "10.63.0.0/16"}},
                    "Group": {"Type": "AWS::EC2::SecurityGroup", "Properties": {
                      "GroupDescription": "app", "VpcId": {"Ref": "Vpc"}}},
                    "Peer": {"Type": "AWS::EC2::SecurityGroup", "Properties": {
                      "GroupDescription": "peer", "VpcId": {"Ref": "Vpc"}}},
                    "FromPeer": {"Type": "AWS::EC2::SecurityGroupIngress", "Properties": {
                      "GroupId": {"Fn::GetAtt": ["Group", "GroupId"]}, "IpProtocol": "tcp",
                      "FromPort": 8080, "ToPort": 8080,
                      "SourceSecurityGroupId": {"Fn::GetAtt": ["Peer", "GroupId"]},
                      "Description": "%s"}}
                  },
                  "Outputs": {"GroupId": {"Value": {"Ref": "Group"}}}
                }
                """.formatted(version);
    }
}
