package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.SecurityGroupRule;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A standalone ingress naming SourceSecurityGroupId without an owner is stored with the caller's
 * account as the owner, so re-provisioning it with only a new description must still recognise the
 * stored rule rather than authorize it again and fail as a duplicate.
 */
@QuarkusTest
class CloudFormationSecurityGroupPeerRuleUpdateIntegrationTest {

    @Test
    void aPeerRuleWithoutAnOwnerSurvivesADescriptionOnlyUpdate() {
        String stackName = "cfn-sg-peer-" + UUID.randomUUID();
        CloudFormationClient cfn = AwsTestClients.create(CloudFormationClient.builder(), "test", Region.US_EAST_1);
        Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), "test", Region.US_EAST_1);
        try {
            cfn.createStack(r -> r.stackName(stackName).templateBody(template("v1")));
            String groupId = CfnStackWaits.awaitStatus(cfn, stackName, "CREATE_COMPLETE").outputs().getFirst()
                    .outputValue();

            cfn.updateStack(r -> r.stackName(stackName).templateBody(template("v2")));
            CfnStackWaits.awaitStatus(cfn, stackName, "UPDATE_COMPLETE");

            List<SecurityGroupRule> peers = ec2.describeSecurityGroupRules(r -> r.filters(f -> f.name("group-id").values(groupId)))
                    .securityGroupRules().stream().filter(x -> x.referencedGroupInfo() != null && !x.isEgress()).toList();
            assertEquals(1, peers.size());
            assertEquals("v2", peers.getFirst().description());
        } finally {
            cfn.deleteStack(r -> r.stackName(stackName));
            ec2.close();
            cfn.close();
        }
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
