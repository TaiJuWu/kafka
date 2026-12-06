/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements. See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License. You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.apache.kafka.server;

import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.AlterConfigOp;
import org.apache.kafka.clients.admin.ConfigEntry;
import org.apache.kafka.common.Node;
import org.apache.kafka.common.TopicPartitionInfo;
import org.apache.kafka.common.Uuid;
import org.apache.kafka.common.config.ConfigResource;
import org.apache.kafka.common.config.TopicConfig;
import org.apache.kafka.common.internals.Topic;
import org.apache.kafka.common.message.FindCoordinatorRequestData;
import org.apache.kafka.common.protocol.ApiKeys;
import org.apache.kafka.common.requests.FindCoordinatorRequest;
import org.apache.kafka.common.requests.FindCoordinatorRequest.CoordinatorType;
import org.apache.kafka.common.requests.FindCoordinatorResponse;
import org.apache.kafka.common.test.ClusterInstance;
import org.apache.kafka.common.test.api.ClusterConfigProperty;
import org.apache.kafka.common.test.api.ClusterTest;
import org.apache.kafka.common.test.api.ClusterTestDefaults;
import org.apache.kafka.common.test.api.Type;
import org.apache.kafka.test.TestUtils;

import org.junit.jupiter.api.Timeout;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * Checks whether the controller automatically runs an unclean leader election for the internal topics when
 * unclean.leader.election.enable is set at the cluster level. The partition's only ISR member goes down and an
 * out-of-sync replica comes back: it can only become the leader through an unclean election.
 */
@ClusterTestDefaults(
    types = {Type.KRAFT},
    // Each internal topic has one partition on two of the three brokers; the third broker keeps the cluster reachable.
    brokers = 3,
    serverProperties = {
        @ClusterConfigProperty(key = "offsets.topic.num.partitions", value = "1"),
        @ClusterConfigProperty(key = "offsets.topic.replication.factor", value = "2"),
        @ClusterConfigProperty(key = "transaction.state.log.num.partitions", value = "1"),
        @ClusterConfigProperty(key = "transaction.state.log.replication.factor", value = "2"),
        @ClusterConfigProperty(key = "transaction.state.log.min.isr", value = "1"),
        @ClusterConfigProperty(key = "share.coordinator.state.topic.num.partitions", value = "1"),
        @ClusterConfigProperty(key = "share.coordinator.state.topic.replication.factor", value = "2"),
        @ClusterConfigProperty(key = "share.coordinator.state.topic.min.isr", value = "1")
    }
)
public class InternalTopicUncleanElectionIntegrationTest {
    private static final long ELECTION_WAIT_MS = 20000;

    private final ClusterInstance cluster;

    InternalTopicUncleanElectionIntegrationTest(ClusterInstance cluster) {
        this.cluster = cluster;
    }

    @ClusterTest
    @Timeout(120)
    public void testConsumerOffsetsFollowsTheClusterUncleanConfig() throws Exception {
        assertElected(CoordinatorType.GROUP, Topic.GROUP_METADATA_TOPIC_NAME, true, true);
    }

    @ClusterTest
    @Timeout(120)
    public void testShareGroupStateFollowsTheClusterUncleanConfig() throws Exception {
        assertElected(CoordinatorType.SHARE, Topic.SHARE_GROUP_STATE_TOPIC_NAME, true, true);
    }

    @ClusterTest
    @Timeout(120)
    public void testTransactionStateIgnoresTheClusterUncleanConfig() throws Exception {
        assertElected(CoordinatorType.TRANSACTION, Topic.TRANSACTION_STATE_TOPIC_NAME, true, false);
    }

    @ClusterTest
    @Timeout(120)
    public void testConsumerOffsetsWithoutClusterUncleanConfig() throws Exception {
        assertElected(CoordinatorType.GROUP, Topic.GROUP_METADATA_TOPIC_NAME, false, false);
    }

    /**
     * Create the internal topic first, then enable the cluster-level unclean config afterwards, as an operator
     * would when the topic already exists. Take down its only ISR member and bring back the out-of-sync replica,
     * then check whether that replica becomes the leader.
     */
    private void assertElected(CoordinatorType type, String topic, boolean clusterUnclean, boolean expectElected) throws Exception {
        try (Admin admin = cluster.admin()) {
            createInternalTopic(type, topic);
            TestUtils.waitForCondition(() -> describe(admin, topic).isr().size() == 2, 60000, topic + " ISR did not reach 2");

            if (clusterUnclean) {
                admin.incrementalAlterConfigs(Map.of(new ConfigResource(ConfigResource.Type.BROKER, ""), List.of(
                    new AlterConfigOp(new ConfigEntry(TopicConfig.UNCLEAN_LEADER_ELECTION_ENABLE_CONFIG,
                        "true"), AlterConfigOp.OpType.SET)))).all().get();
            }
            String topicUnclean = admin.describeConfigs(List.of(new ConfigResource(ConfigResource.Type.TOPIC, topic)))
                .all().get().values().iterator().next().get(TopicConfig.UNCLEAN_LEADER_ELECTION_ENABLE_CONFIG).value();

            TopicPartitionInfo before = describe(admin, topic);
            int leader = before.leader().id();
            int follower = ids(before.replicas()).stream().filter(id -> id != leader).findFirst().orElseThrow();

            cluster.shutdownBroker(follower);
            TestUtils.waitForCondition(() -> ids(describe(admin, topic).isr()).equals(List.of(leader)), 60000,
                "the ISR did not shrink to the leader");
            cluster.shutdownBroker(leader);
            TestUtils.waitForCondition(() -> describe(admin, topic).leader() == null, 60000, "the partition still has a leader");

            cluster.startBroker(follower);
            long deadline = System.currentTimeMillis() + ELECTION_WAIT_MS;
            while (System.currentTimeMillis() < deadline && describe(admin, topic).leader() == null) {
                Thread.sleep(100);
            }
            TopicPartitionInfo after = describe(admin, topic);
            System.out.println("[INTERNAL-UNCLEAN] " + topic + " cluster unclean=" + clusterUnclean
                + " topic unclean=" + topicUnclean + " leader " + leader + " down, out-of-sync replica " + follower
                + " back -> leader=" + (after.leader() == null ? "none" : after.leader().id())
                + " isr=" + ids(after.isr()) + " elr=" + ids(after.elr()));

            if (expectElected) {
                assertEquals(follower, after.leader() == null ? -1 : after.leader().id(),
                    "the out-of-sync replica should be elected by an unclean election");
            } else {
                assertNull(after.leader(), "no unclean election should happen for " + topic);
            }
        }
    }

    /** FindCoordinator makes the broker create the internal topic of the coordinator. */
    private void createInternalTopic(CoordinatorType type, String topic) throws Exception {
        String key = type == CoordinatorType.SHARE ? "group:" + Uuid.randomUuid() + ":0" : "key";
        FindCoordinatorRequest request = new FindCoordinatorRequest.Builder(new FindCoordinatorRequestData()
            .setKeyType(type.id())
            .setCoordinatorKeys(List.of(key)))
            .build(ApiKeys.FIND_COORDINATOR.latestVersion());
        int port = cluster.brokerBoundPorts().get(0);
        TestUtils.waitForCondition(() -> {
            FindCoordinatorResponse response = IntegrationTestUtils.connectAndReceive(request, port);
            return response.data().coordinators().get(0).errorCode() == 0;
        }, 60000, topic + " was not created");
    }

    private static TopicPartitionInfo describe(Admin admin, String topic) throws Exception {
        return admin.describeTopics(List.of(topic)).allTopicNames().get().get(topic).partitions().get(0);
    }

    private static List<Integer> ids(List<Node> nodes) {
        return new ArrayList<>(nodes.stream().map(Node::id).collect(Collectors.toList()));
    }
}
