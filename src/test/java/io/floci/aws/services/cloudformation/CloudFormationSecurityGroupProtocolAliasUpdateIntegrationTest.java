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
 * EC2 treats the protocol number 6 and the keyword tcp as one protocol, so an inline rule that
 * changes spelling between updates is the same rule and must not be authorized a second time.
 */
@QuarkusTest
class CloudFormationSecurityGroupProtocolAliasUpdateIntegrationTest {

    @Test
    void anInlineRuleChangingFromTcpToSixStaysOneRule() {
        String stackName = "cfn-sg-proto-" + UUID.randomUUID();
        CloudFormationClient cfn = AwsTestClients.create(CloudFormationClient.builder(), "test", Region.US_EAST_1);
        Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), "test", Region.US_EAST_1);
        try {
            cfn.createStack(r -> r.stackName(stackName).templateBody(template("tcp")));
            String groupId = CfnStackWaits.awaitStatus(cfn, stackName, "CREATE_COMPLETE").outputs().getFirst()
                    .outputValue();

            cfn.updateStack(r -> r.stackName(stackName).templateBody(template("6")));
            CfnStackWaits.awaitStatus(cfn, stackName, "UPDATE_COMPLETE");

            List<SecurityGroupRule> ingress = ec2.describeSecurityGroupRules(r -> r.filters(f -> f.name("group-id").values(groupId)))
                    .securityGroupRules().stream().filter(x -> !x.isEgress()).toList();
            assertEquals(1, ingress.size());
            assertEquals(22, ingress.getFirst().fromPort());
        } finally {
            cfn.deleteStack(r -> r.stackName(stackName));
            ec2.close();
            cfn.close();
        }
    }

    private static String template(String protocol) {
        return """
                {
                  "Resources": {
                    "Vpc": {"Type": "AWS::EC2::VPC", "Properties": {"CidrBlock": "10.64.0.0/16"}},
                    "Group": {"Type": "AWS::EC2::SecurityGroup", "Properties": {
                      "GroupDescription": "app", "VpcId": {"Ref": "Vpc"},
                      "SecurityGroupIngress": [{"IpProtocol": "%s", "FromPort": 22, "ToPort": 22,
                        "CidrIp": "10.0.0.0/8"}]}}
                  },
                  "Outputs": {"GroupId": {"Value": {"Ref": "Group"}}}
                }
                """.formatted(protocol);
    }
}
