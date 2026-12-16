package com.floci.test;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.DescribeStacksRequest;
import software.amazon.awssdk.services.cloudformation.model.StackStatus;
import software.amazon.awssdk.services.rds.RdsClient;
import software.amazon.awssdk.services.rds.model.DbClusterNotFoundException;
import software.amazon.awssdk.services.rds.model.DbClusterSnapshotNotFoundException;

import java.time.Duration;
import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("CloudFormation RDS cluster resources")
class CloudFormationRdsClusterTest {

    @Test
    @DisplayName("ManageMasterUserPassword reports a MasterUserSecret on the cluster")
    void managedMasterUserPasswordReportsSecret() throws InterruptedException {
        String clusterId = TestFixtures.uniqueName("cfn-cluster-secret");
        String template = """
                {
                  "Resources": {
                    "Cluster": {
                      "Type": "AWS::RDS::DBCluster",
                      "Properties": {
                        "DBClusterIdentifier": "%s",
                        "Engine": "aurora-postgresql",
                        "MasterUsername": "admin",
                        "ManageMasterUserPassword": true
                      }
                    }
                  }
                }
                """.formatted(clusterId);

        try (CloudFormationClient cloudFormation = TestFixtures.cloudFormationClient();
             RdsClient rds = TestFixtures.rdsClient()) {
            String stackName = TestFixtures.uniqueName("cfn-cluster-secret");
            try {
                cloudFormation.createStack(r -> r.stackName(stackName).templateBody(template));
                assertThat(waitForTerminal(cloudFormation, stackName)).isEqualTo(StackStatus.CREATE_COMPLETE);

                assertThat(rds.describeDBClusters(r -> r.dbClusterIdentifier(clusterId))
                        .dbClusters().get(0).masterUserSecret().secretArn()).isNotBlank();
            } finally {
                deleteStack(cloudFormation, stackName);
            }
        }
    }

    @Test
    @DisplayName("DBClusterSnapshot exists after create and is removed with the stack")
    void clusterSnapshotLifecycle() throws InterruptedException {
        String clusterId = TestFixtures.uniqueName("cfn-cluster-snap");
        String snapshotId = TestFixtures.uniqueName("cfn-snap");
        String template = """
                {
                  "Resources": {
                    "Cluster": {
                      "Type": "AWS::RDS::DBCluster",
                      "Properties": {
                        "DBClusterIdentifier": "%s",
                        "Engine": "aurora-postgresql",
                        "MasterUsername": "admin",
                        "MasterUserPassword": "Secret12345"
                      }
                    },
                    "Snapshot": {
                      "Type": "AWS::RDS::ClusterSnapshot",
                      "Properties": {
                        "DBClusterSnapshotIdentifier": "%s",
                        "DBClusterIdentifier": {"Ref": "Cluster"}
                      }
                    }
                  }
                }
                """.formatted(clusterId, snapshotId);

        try (CloudFormationClient cloudFormation = TestFixtures.cloudFormationClient();
             RdsClient rds = TestFixtures.rdsClient()) {
            String stackName = TestFixtures.uniqueName("cfn-cluster-snap");
            try {
                cloudFormation.createStack(r -> r.stackName(stackName).templateBody(template));
                assertThat(waitForTerminal(cloudFormation, stackName)).isEqualTo(StackStatus.CREATE_COMPLETE);

                assertThat(rds.describeDBClusterSnapshots(r -> r.dbClusterSnapshotIdentifier(snapshotId))
                        .dbClusterSnapshots()).hasSize(1);

                cloudFormation.deleteStack(r -> r.stackName(stackName));
                assertThat(waitForGone(cloudFormation, stackName)).isTrue();
                assertThatThrownBy(() -> rds.describeDBClusterSnapshots(
                        r -> r.dbClusterSnapshotIdentifier(snapshotId)))
                        .isInstanceOf(DbClusterSnapshotNotFoundException.class);
                assertThatThrownBy(() -> rds.describeDBClusters(r -> r.dbClusterIdentifier(clusterId)))
                        .isInstanceOf(DbClusterNotFoundException.class);
            } finally {
                deleteStack(cloudFormation, stackName);
            }
        }
    }

    private static StackStatus waitForTerminal(CloudFormationClient cloudFormation, String stackName)
            throws InterruptedException {
        Instant deadline = Instant.now().plus(Duration.ofSeconds(60));
        while (Instant.now().isBefore(deadline)) {
            StackStatus status = cloudFormation.describeStacks(DescribeStacksRequest.builder()
                    .stackName(stackName).build()).stacks().get(0).stackStatus();
            if (!status.toString().endsWith("_IN_PROGRESS")) {
                return status;
            }
            Thread.sleep(500);
        }
        throw new AssertionError("Stack " + stackName + " did not reach a terminal state");
    }

    private static boolean waitForGone(CloudFormationClient cloudFormation, String stackName)
            throws InterruptedException {
        Instant deadline = Instant.now().plus(Duration.ofSeconds(60));
        while (Instant.now().isBefore(deadline)) {
            try {
                StackStatus status = cloudFormation.describeStacks(r -> r.stackName(stackName))
                        .stacks().get(0).stackStatus();
                if (status == StackStatus.DELETE_COMPLETE) {
                    return true;
                }
            } catch (Exception e) {
                return true; // a deleted stack is no longer described by name
            }
            Thread.sleep(500);
        }
        return false;
    }

    private static void deleteStack(CloudFormationClient cloudFormation, String stackName) {
        try {
            cloudFormation.deleteStack(r -> r.stackName(stackName));
        } catch (Exception e) {
            System.err.printf("Unable to delete compatibility stack %s: %s%n", stackName, e.getMessage());
        }
    }
}
