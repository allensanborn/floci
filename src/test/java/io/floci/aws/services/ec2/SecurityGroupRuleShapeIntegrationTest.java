package io.floci.aws.services.ec2;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.path.xml.XmlPath;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;

import static io.floci.aws.testing.Ec2Requests.ec2;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.startsWith;

/**
 * How security group rules read back after authorize, revoke and description updates. SDK-client coverage of the
 * same operations is in {@link SecurityGroupRuleSdkIntegrationTest}.
 */
@QuarkusTest
class SecurityGroupRuleShapeIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";
    private static final String PEER = "10.9.0.0/16";

    /** A group in its own VPC: only the default VPC forgives a revoke of a rule the group lacks. */
    private static String newGroup(int vpcOctet) {
        String vpcId = ec2("CreateVpc", ACCOUNT, REGION).formParam("CidrBlock", "10." + vpcOctet + ".0.0/16")
                .post("/").then().statusCode(200).extract().path("CreateVpcResponse.vpc.vpcId");
        return ec2("CreateSecurityGroup", ACCOUNT, REGION).formParam("GroupName", "sg-" + UUID.randomUUID())
                .formParam("GroupDescription", "rules").formParam("VpcId", vpcId)
                .post("/").then().statusCode(200).extract().path("CreateSecurityGroupResponse.groupId");
    }

    private static RequestSpecification permission(RequestSpecification r, String protocol, String ports, String cidr) {
        r = r.formParam("IpPermissions.1.IpProtocol", protocol);
        if (ports != null) {
            r = r.formParam("IpPermissions.1.FromPort", ports).formParam("IpPermissions.1.ToPort", ports);
        }
        return r.formParam("IpPermissions.1.IpRanges.1.CidrIp", cidr);
    }

    private static XmlPath rules(String groupId) {
        return ec2("DescribeSecurityGroupRules", ACCOUNT, REGION).formParam("Filter.1.Name", "group-id")
                .formParam("Filter.1.Value.1", groupId).post("/").then().statusCode(200).extract().xmlPath();
    }

    @Test
    void protocolKeywordsAreCaseInsensitiveAliases() {
        String groupId = newGroup(201);

        XmlPath granted = permission(ec2("AuthorizeSecurityGroupIngress", ACCOUNT, REGION).formParam("GroupId", groupId), "all", "0", PEER)
                .post("/").then().statusCode(200).extract().xmlPath();
        assertThat(granted.getString("AuthorizeSecurityGroupIngressResponse.securityGroupRuleSet.item.ipProtocol"), equalTo("-1"));
        assertThat(granted.getString("AuthorizeSecurityGroupIngressResponse.securityGroupRuleSet.item.fromPort"), equalTo("-1"));
        assertThat(granted.getString("AuthorizeSecurityGroupIngressResponse.securityGroupRuleSet.item.toPort"), equalTo("-1"));

        for (String alias : List.of("ALL", "-1")) {
            permission(ec2("AuthorizeSecurityGroupIngress", ACCOUNT, REGION).formParam("GroupId", groupId), alias, "0", PEER)
                    .post("/").then().statusCode(400)
                    .body(containsString("InvalidPermission.Duplicate"))
                    .body(containsString("peer: " + PEER + ", ALL, ALLOW"));
        }

        XmlPath tcp = permission(ec2("AuthorizeSecurityGroupIngress", ACCOUNT, REGION).formParam("GroupId", groupId), "TCP", "0", PEER)
                .post("/").then().statusCode(200).extract().xmlPath();
        assertThat(tcp.getString("AuthorizeSecurityGroupIngressResponse.securityGroupRuleSet.item.ipProtocol"), equalTo("tcp"));
        permission(ec2("AuthorizeSecurityGroupIngress", ACCOUNT, REGION).formParam("GroupId", groupId), "Tcp", "0", PEER)
                .post("/").then().statusCode(400)
                .body(containsString("peer: " + PEER + ", TCP, from port: 0, to port: 0, ALLOW"));

        // The group's own view of the same rules: all traffic carries no ports.
        XmlPath group = ec2("DescribeSecurityGroups", ACCOUNT, REGION).formParam("GroupId.1", groupId)
                .post("/").then().statusCode(200).extract().xmlPath();
        List<String> protocols = group.getList("DescribeSecurityGroupsResponse.securityGroupInfo.item.ipPermissions.item.ipProtocol");
        assertThat(protocols, equalTo(List.of("-1", "tcp")));
        assertThat(group.getString("DescribeSecurityGroupsResponse.securityGroupInfo.item.ipPermissions.item[0].fromPort"), equalTo(""));
    }

    @Test
    void implicitEgressRuleReadsBackAsAllTrafficWithPortsMinusOne() {
        String groupId = newGroup(202);

        XmlPath rules = rules(groupId);
        assertThat(rules.getList("DescribeSecurityGroupRulesResponse.securityGroupRuleSet.item"), hasSize(1));
        assertThat(rules.getString("DescribeSecurityGroupRulesResponse.securityGroupRuleSet.item.ipProtocol"), equalTo("-1"));
        assertThat(rules.getString("DescribeSecurityGroupRulesResponse.securityGroupRuleSet.item.fromPort"), equalTo("-1"));
        assertThat(rules.getString("DescribeSecurityGroupRulesResponse.securityGroupRuleSet.item.toPort"), equalTo("-1"));
        XmlPath group = ec2("DescribeSecurityGroups", ACCOUNT, REGION).formParam("GroupId.1", groupId)
                .post("/").then().statusCode(200).extract().xmlPath();
        assertThat(group.getString("DescribeSecurityGroupsResponse.securityGroupInfo.item.ipPermissionsEgress.item.fromPort"), equalTo(""));
    }

    @Test
    void allTrafficEgressRevokeIgnoresPortsAndNamesTheRevokedRule() {
        String groupId = newGroup(203);
        String ruleId = rules(groupId).getString("DescribeSecurityGroupRulesResponse.securityGroupRuleSet.item.securityGroupRuleId");

        XmlPath revoked = permission(ec2("RevokeSecurityGroupEgress", ACCOUNT, REGION).formParam("GroupId", groupId), "-1", "22", "0.0.0.0/0")
                .post("/").then().statusCode(200).extract().xmlPath();
        assertThat(revoked.getString("RevokeSecurityGroupEgressResponse.return"), equalTo("true"));
        assertThat(revoked.getList("RevokeSecurityGroupEgressResponse.revokedSecurityGroupRuleSet.item.securityGroupRuleId"),
                equalTo(List.of(ruleId)));
        // Read back through a separate call: the rule record is gone, not just the group's permission.
        assertThat(rules(groupId).getList("DescribeSecurityGroupRulesResponse.securityGroupRuleSet.item"), empty());

        permission(ec2("RevokeSecurityGroupEgress", ACCOUNT, REGION).formParam("GroupId", groupId), "-1", "22", "0.0.0.0/0")
                .post("/").then().statusCode(400).body(containsString("InvalidPermission.NotFound"));
    }

    @Test
    void updatingEgressRuleDescriptionsChangesWhatIsReadBack() {
        String groupId = newGroup(204);
        permission(ec2("AuthorizeSecurityGroupEgress", ACCOUNT, REGION).formParam("GroupId", groupId), "tcp", "443", "10.0.0.0/8")
                .formParam("IpPermissions.1.IpRanges.1.Description", "initial")
                .post("/").then().statusCode(200);

        permission(ec2("UpdateSecurityGroupRuleDescriptionsEgress", ACCOUNT, REGION).formParam("GroupId", groupId), "tcp", "443", "10.0.0.0/8")
                .formParam("IpPermissions.1.IpRanges.1.Description", "updated")
                .post("/").then().statusCode(200);

        assertThat(rules(groupId).getString(
                "DescribeSecurityGroupRulesResponse.securityGroupRuleSet.item.find { it.cidrIpv4 == '10.0.0.0/8' }.description"),
                equalTo("updated"));
        XmlPath group = ec2("DescribeSecurityGroups", ACCOUNT, REGION).formParam("GroupId.1", groupId)
                .post("/").then().statusCode(200).extract().xmlPath();
        assertThat(group.getString("DescribeSecurityGroupsResponse.securityGroupInfo.item.ipPermissionsEgress.item"
                + ".find { it.ipProtocol == 'tcp' }.ipRanges.item.description"), equalTo("updated"));
    }

    @Test
    void protocolsWithoutPortsAreStoredPortlessWhateverPortsWereSent() {
        String groupId = newGroup(205);

        for (String protocol : List.of("50", "132")) {
            XmlPath granted = permission(ec2("AuthorizeSecurityGroupIngress", ACCOUNT, REGION).formParam("GroupId", groupId), protocol, "0", PEER)
                    .post("/").then().statusCode(200).extract().xmlPath();
            assertThat(granted.getString("AuthorizeSecurityGroupIngressResponse.securityGroupRuleSet.item.fromPort"), equalTo("-1"));
            assertThat(granted.getString("AuthorizeSecurityGroupIngressResponse.securityGroupRuleSet.item.toPort"), equalTo("-1"));
        }
        // The same rule sent without ports is a duplicate, described without a port range.
        permission(ec2("AuthorizeSecurityGroupIngress", ACCOUNT, REGION).formParam("GroupId", groupId), "50", null, PEER)
                .post("/").then().statusCode(400)
                .body(containsString("InvalidPermission.Duplicate"))
                .body(containsString("peer: " + PEER + ", 50, ALLOW"));
        XmlPath group = ec2("DescribeSecurityGroups", ACCOUNT, REGION).formParam("GroupId.1", groupId)
                .post("/").then().statusCode(200).extract().xmlPath();
        assertThat(group.getString("DescribeSecurityGroupsResponse.securityGroupInfo.item.ipPermissions.item[0].fromPort"), equalTo(""));
    }

    @Test
    void duplicateMessageDescribesIcmpAsTypeAndCode() {
        String groupId = newGroup(206);
        permission(ec2("AuthorizeSecurityGroupIngress", ACCOUNT, REGION).formParam("GroupId", groupId), "icmp", "8", PEER)
                .post("/").then().statusCode(200);
        permission(ec2("AuthorizeSecurityGroupIngress", ACCOUNT, REGION).formParam("GroupId", groupId), "icmp", "8", PEER)
                .post("/").then().statusCode(400)
                .body(containsString("peer: " + PEER + ", ICMP, type: 8, code: 8, ALLOW"));
    }

    @Test
    void ruleDescriptionsCanBeUpdatedByRuleIdAndGroupName() {
        String groupId = newGroup(207);
        permission(ec2("AuthorizeSecurityGroupIngress", ACCOUNT, REGION).formParam("GroupId", groupId), "tcp", "22", PEER)
                .formParam("IpPermissions.1.IpRanges.1.Description", "initial")
                .post("/").then().statusCode(200);
        String ruleId = rules(groupId).getString(
                "DescribeSecurityGroupRulesResponse.securityGroupRuleSet.item.find { it.cidrIpv4 == '" + PEER + "' }.securityGroupRuleId");

        ec2("UpdateSecurityGroupRuleDescriptionsIngress", ACCOUNT, REGION).formParam("GroupId", groupId)
                .formParam("SecurityGroupRuleDescription.1.SecurityGroupRuleId", ruleId)
                .formParam("SecurityGroupRuleDescription.1.Description", "by id")
                .post("/").then().statusCode(200);
        assertThat(rules(groupId).getString(
                "DescribeSecurityGroupRulesResponse.securityGroupRuleSet.item.find { it.cidrIpv4 == '" + PEER + "' }.description"),
                equalTo("by id"));

        ec2("UpdateSecurityGroupRuleDescriptionsIngress", ACCOUNT, REGION).formParam("GroupId", groupId)
                .formParam("SecurityGroupRuleDescription.1.SecurityGroupRuleId", "sgr-0123456789abcdef0")
                .formParam("SecurityGroupRuleDescription.1.Description", "x")
                .post("/").then().statusCode(400).body(containsString("InvalidSecurityGroupRuleId.NotFound"));

        // GroupName stands in for GroupId, within the default VPC.
        String name = "sg-" + UUID.randomUUID();
        String defaultGroupId = ec2("CreateSecurityGroup", ACCOUNT, REGION).formParam("GroupName", name)
                .formParam("GroupDescription", "rules").post("/").then().statusCode(200)
                .extract().path("CreateSecurityGroupResponse.groupId");
        permission(ec2("AuthorizeSecurityGroupIngress", ACCOUNT, REGION).formParam("GroupId", defaultGroupId), "tcp", "22", PEER)
                .post("/").then().statusCode(200);
        String namedRuleId = rules(defaultGroupId).getString(
                "DescribeSecurityGroupRulesResponse.securityGroupRuleSet.item.find { it.cidrIpv4 == '" + PEER + "' }.securityGroupRuleId");
        ec2("UpdateSecurityGroupRuleDescriptionsIngress", ACCOUNT, REGION).formParam("GroupName", name)
                .formParam("SecurityGroupRuleDescription.1.SecurityGroupRuleId", namedRuleId)
                .formParam("SecurityGroupRuleDescription.1.Description", "by name")
                .post("/").then().statusCode(200);
        assertThat(rules(defaultGroupId).getString(
                "DescribeSecurityGroupRulesResponse.securityGroupRuleSet.item.find { it.cidrIpv4 == '" + PEER + "' }.description"),
                equalTo("by name"));
    }

    @Test
    void ipPermissionsFormResolvesGroupNameAndRequiresAGroup() {
        String name = "sg-" + UUID.randomUUID();
        String groupId = ec2("CreateSecurityGroup", ACCOUNT, REGION).formParam("GroupName", name)
                .formParam("GroupDescription", "rules").post("/").then().statusCode(200)
                .extract().path("CreateSecurityGroupResponse.groupId");
        permission(ec2("AuthorizeSecurityGroupIngress", ACCOUNT, REGION).formParam("GroupId", groupId), "tcp", "22", PEER)
                .formParam("IpPermissions.1.IpRanges.1.Description", "initial")
                .post("/").then().statusCode(200);

        permission(ec2("UpdateSecurityGroupRuleDescriptionsIngress", ACCOUNT, REGION).formParam("GroupName", name), "tcp", "22", PEER)
                .formParam("IpPermissions.1.IpRanges.1.Description", "by name")
                .post("/").then().statusCode(200);
        assertThat(rules(groupId).getString(
                "DescribeSecurityGroupRulesResponse.securityGroupRuleSet.item.find { it.cidrIpv4 == '" + PEER + "' }.description"),
                equalTo("by name"));

        permission(ec2("UpdateSecurityGroupRuleDescriptionsIngress", ACCOUNT, REGION), "tcp", "22", PEER)
                .post("/").then().statusCode(400).body(containsString("MissingParameter"));
    }

    @Test
    void ruleIdFormWithoutDescriptionClearsIt() {
        String groupId = newGroup(230);
        permission(ec2("AuthorizeSecurityGroupIngress", ACCOUNT, REGION).formParam("GroupId", groupId), "tcp", "22", PEER)
                .formParam("IpPermissions.1.IpRanges.1.Description", "initial")
                .post("/").then().statusCode(200);
        String ruleId = rules(groupId).getString(
                "DescribeSecurityGroupRulesResponse.securityGroupRuleSet.item.find { it.cidrIpv4 == '" + PEER + "' }.securityGroupRuleId");

        ec2("UpdateSecurityGroupRuleDescriptionsIngress", ACCOUNT, REGION).formParam("GroupId", groupId)
                .formParam("SecurityGroupRuleDescription.1.SecurityGroupRuleId", ruleId)
                .post("/").then().statusCode(200);

        assertThat(rules(groupId).getString(
                "DescribeSecurityGroupRulesResponse.securityGroupRuleSet.item.find { it.cidrIpv4 == '" + PEER + "' }.description"),
                equalTo(""));
    }

    private static String ruleIdOf(String groupId, String cidr) {
        return rules(groupId).getString("DescribeSecurityGroupRulesResponse.securityGroupRuleSet.item"
                + ".find { it.cidrIpv4 == '" + cidr + "' }.securityGroupRuleId");
    }

    private static RequestSpecification modify(String groupId) {
        return ec2("ModifySecurityGroupRules", ACCOUNT, REGION).formParam("GroupId", groupId);
    }

    private static String entry(int i, String field) {
        return "SecurityGroupRule." + i + ".SecurityGroupRule." + field;
    }

    @Test
    void modifyChecksEveryEntryBeforeChangingAny() {
        String groupId = newGroup(231);
        permission(ec2("AuthorizeSecurityGroupIngress", ACCOUNT, REGION).formParam("GroupId", groupId), "tcp", "22", PEER)
                .post("/").then().statusCode(200);
        permission(ec2("AuthorizeSecurityGroupIngress", ACCOUNT, REGION).formParam("GroupId", groupId), "tcp", "23", "10.7.0.0/16")
                .post("/").then().statusCode(200);
        String ruleId = ruleIdOf(groupId, PEER);

        modify(groupId)
                .formParam("SecurityGroupRule.1.SecurityGroupRuleId", ruleId)
                .formParam(entry(1, "IpProtocol"), "tcp").formParam(entry(1, "FromPort"), "80")
                .formParam(entry(1, "ToPort"), "80").formParam(entry(1, "CidrIpv4"), PEER)
                .formParam("SecurityGroupRule.2.SecurityGroupRuleId", ruleIdOf(groupId, "10.7.0.0/16"))
                .formParam(entry(2, "FromPort"), "http")
                .post("/").then().statusCode(400);

        assertThat(rules(groupId).getString("DescribeSecurityGroupRulesResponse.securityGroupRuleSet.item"
                + ".find { it.cidrIpv4 == '" + PEER + "' }.fromPort"), equalTo("22"));
    }

    @Test
    void modifyRefusesAnEntryNamingTwoSources() {
        String groupId = newGroup(232);
        permission(ec2("AuthorizeSecurityGroupIngress", ACCOUNT, REGION).formParam("GroupId", groupId), "tcp", "22", PEER)
                .post("/").then().statusCode(200);

        modify(groupId).formParam("SecurityGroupRule.1.SecurityGroupRuleId", ruleIdOf(groupId, PEER))
                .formParam(entry(1, "CidrIpv4"), "10.8.0.0/16").formParam(entry(1, "CidrIpv6"), "2001:db8::/64")
                .post("/").then().statusCode(400).body(containsString("InvalidParameterCombination"));
        assertThat(ruleIdOf(groupId, PEER), startsWith("sgr-"));
    }

    @Test
    void modifyRefusesToChangeTheRuleSourceType() {
        String groupId = newGroup(233);
        permission(ec2("AuthorizeSecurityGroupIngress", ACCOUNT, REGION).formParam("GroupId", groupId), "tcp", "22", PEER)
                .post("/").then().statusCode(200);

        modify(groupId).formParam("SecurityGroupRule.1.SecurityGroupRuleId", ruleIdOf(groupId, PEER))
                .formParam(entry(1, "CidrIpv6"), "2001:db8::/64")
                .post("/").then().statusCode(400).body(containsString("InvalidParameterValue"))
                .body(containsString("cannot change the rule type"));
        assertThat(ruleIdOf(groupId, PEER), startsWith("sgr-"));
    }

    @Test
    void modifyAnswersAMalformedPortWithAnInvalidParameterValue() {
        String groupId = newGroup(234);
        permission(ec2("AuthorizeSecurityGroupIngress", ACCOUNT, REGION).formParam("GroupId", groupId), "tcp", "22", PEER)
                .post("/").then().statusCode(200);

        modify(groupId).formParam("SecurityGroupRule.1.SecurityGroupRuleId", ruleIdOf(groupId, PEER))
                .formParam(entry(1, "CidrIpv4"), PEER).formParam(entry(1, "FromPort"), "http")
                .post("/").then().statusCode(400).body(containsString("InvalidParameterValue"));
    }

    private static String ruleToModify(int vpcOctet) {
        String groupId = newGroup(vpcOctet);
        permission(ec2("AuthorizeSecurityGroupIngress", ACCOUNT, REGION).formParam("GroupId", groupId), "tcp", "22", PEER)
                .post("/").then().statusCode(200);
        return groupId;
    }

    @Test
    void modifyRefusesTheSameRuleIdNamedTwice() {
        String groupId = ruleToModify(235);
        String ruleId = ruleIdOf(groupId, PEER);

        modify(groupId)
                .formParam("SecurityGroupRule.1.SecurityGroupRuleId", ruleId)
                .formParam(entry(1, "IpProtocol"), "tcp").formParam(entry(1, "FromPort"), "80")
                .formParam(entry(1, "ToPort"), "80").formParam(entry(1, "CidrIpv4"), PEER)
                .formParam("SecurityGroupRule.2.SecurityGroupRuleId", ruleId)
                .formParam(entry(2, "IpProtocol"), "tcp").formParam(entry(2, "FromPort"), "81")
                .formParam(entry(2, "ToPort"), "81").formParam(entry(2, "CidrIpv4"), PEER)
                .post("/").then().statusCode(400).body(containsString("InvalidParameterValue"))
                .body(containsString("named more than once"));

        assertThat(rules(groupId).getString("DescribeSecurityGroupRulesResponse.securityGroupRuleSet.item"
                + ".find { it.cidrIpv4 == '" + PEER + "' }.fromPort"), equalTo("22"));
    }

    @Test
    void modifyDryRunReportsAnInvalidEntryRatherThanDryRunOperation() {
        String groupId = ruleToModify(236);

        modify(groupId).formParam("DryRun", "true")
                .formParam("SecurityGroupRule.1.SecurityGroupRuleId", ruleIdOf(groupId, PEER))
                .formParam(entry(1, "CidrIpv4"), PEER).formParam(entry(1, "FromPort"), "http")
                .post("/").then().statusCode(400).body(containsString("InvalidParameterValue"));
        modify(groupId).formParam("DryRun", "true")
                .formParam("SecurityGroupRule.1.SecurityGroupRuleId", ruleIdOf(groupId, PEER))
                .formParam(entry(1, "CidrIpv4"), PEER).formParam(entry(1, "FromPort"), "80")
                .formParam(entry(1, "ToPort"), "80")
                .post("/").then().statusCode(412).body(containsString("DryRunOperation"));
    }

    @Test
    void modifyRefusesAnEntryNamingNoSource() {
        String groupId = ruleToModify(237);

        modify(groupId).formParam("SecurityGroupRule.1.SecurityGroupRuleId", ruleIdOf(groupId, PEER))
                .formParam(entry(1, "FromPort"), "80").formParam(entry(1, "ToPort"), "80")
                .post("/").then().statusCode(400).body(containsString("MissingParameter"));
    }

    @Test
    void modifyValidatesTheProtocolAndPortRange() {
        String groupId = ruleToModify(238);
        String ruleId = ruleIdOf(groupId, PEER);

        modify(groupId).formParam("SecurityGroupRule.1.SecurityGroupRuleId", ruleId)
                .formParam(entry(1, "CidrIpv4"), PEER).formParam(entry(1, "IpProtocol"), "bogus")
                .post("/").then().statusCode(400).body(containsString("InvalidParameterValue"))
                .body(containsString("Invalid IP protocol"));
        modify(groupId).formParam("SecurityGroupRule.1.SecurityGroupRuleId", ruleId)
                .formParam(entry(1, "CidrIpv4"), PEER).formParam(entry(1, "FromPort"), "99999")
                .formParam(entry(1, "ToPort"), "99999")
                .post("/").then().statusCode(400).body(containsString("InvalidParameterValue"));
        modify(groupId).formParam("SecurityGroupRule.1.SecurityGroupRuleId", ruleId)
                .formParam(entry(1, "CidrIpv4"), PEER).formParam(entry(1, "FromPort"), "90")
                .formParam(entry(1, "ToPort"), "80")
                .post("/").then().statusCode(400).body(containsString("InvalidPermission.Malformed"));
    }
}
