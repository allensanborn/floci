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
 * EC2 treats the protocol number 6 and the keyword tcp as one protocol, so an inline rule that
 * changes spelling between updates is the same rule and must not be authorized a second time.
 */
@QuarkusTest
class CloudFormationSecurityGroupProtocolAliasUpdateIntegrationTest {

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-sg-proto");

    @Test
    void anInlineRuleChangingFromTcpToSixStaysOneRule() {
        String groupId = CfnStackWaits.output(stack.create(template("tcp")), "GroupId");

        stack.update(template("6"), "UPDATE_COMPLETE");

        List<SecurityGroupRule> ingress = stack.client(Ec2Client.builder())
                .describeSecurityGroupRules(r -> r.filters(f -> f.name("group-id").values(groupId)))
                .securityGroupRules().stream().filter(x -> !x.isEgress()).toList();
        assertEquals(1, ingress.size());
        assertEquals(22, ingress.getFirst().fromPort());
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
