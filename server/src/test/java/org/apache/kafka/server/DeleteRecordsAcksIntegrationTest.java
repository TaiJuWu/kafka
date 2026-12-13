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
import org.apache.kafka.clients.admin.DeleteRecordsAcks;
import org.apache.kafka.clients.admin.DeleteRecordsOptions;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.admin.RecordsToDelete;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.Node;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.TopicPartitionInfo;
import org.apache.kafka.common.config.TopicConfig;
import org.apache.kafka.common.errors.TimeoutException;
import org.apache.kafka.common.errors.UnsupportedVersionException;
import org.apache.kafka.common.serialization.StringSerializer;
import org.apache.kafka.common.test.ClusterInstance;
import org.apache.kafka.common.test.api.ClusterConfigProperty;
import org.apache.kafka.common.test.api.ClusterTest;
import org.apache.kafka.common.test.api.ClusterTestDefaults;
import org.apache.kafka.common.test.api.Type;
import org.apache.kafka.server.config.ReplicationConfigs;
import org.apache.kafka.server.config.ServerConfigs;
import org.apache.kafka.test.TestUtils;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutionException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * One follower of a three-replica partition stops fetching while its broker stays up, and the DeleteRecords
 * acks mode decides whether the request waits for it.
 */
@ClusterTestDefaults(
    types = {Type.KRAFT},
    brokers = 3,
    serverProperties = {
        @ClusterConfigProperty(key = ReplicationConfigs.REPLICA_LAG_TIME_MAX_MS_CONFIG, value = "2000"),
        @ClusterConfigProperty(key = ServerConfigs.UNSTABLE_API_VERSIONS_ENABLE_CONFIG, value = "true")
    }
)
public class DeleteRecordsAcksIntegrationTest {
    private static final String TOPIC = "delete-records-acks";
    private static final TopicPartition TP = new TopicPartition(TOPIC, 0);
    private static final long DELETE_OFFSET = 50;

    private final ClusterInstance cluster;

    DeleteRecordsAcksIntegrationTest(ClusterInstance cluster) {
        this.cluster = cluster;
    }

    @ClusterTest
    public void testAllLiveReplicasWaitsForFollowerOutsideTheIsr() throws Exception {
        try (Admin admin = cluster.admin()) {
            Stalled stalled = stallFollowerOutsideTheIsr(admin, Map.of());

            ExecutionException e = assertThrows(ExecutionException.class,
                () -> deleteRecords(admin, DeleteRecordsAcks.ALL_LIVE_REPLICAS, 5000));
            assertInstanceOf(TimeoutException.class, e.getCause());
            assertEquals(DELETE_OFFSET, logStartOffset(stalled.leader));
            assertEquals(0, logStartOffset(stalled.follower));
        }
    }

    @ClusterTest
    public void testInSyncReplicasDoesNotWaitForFollowerOutsideTheIsr() throws Exception {
        try (Admin admin = cluster.admin()) {
            Stalled stalled = stallFollowerOutsideTheIsr(admin, Map.of());

            assertEquals(DELETE_OFFSET, deleteRecords(admin, DeleteRecordsAcks.IN_SYNC_REPLICAS, 5000));
            for (int id : stalled.isr) {
                assertEquals(DELETE_OFFSET, logStartOffset(id));
            }
            assertEquals(0, logStartOffset(stalled.follower));
        }
    }

    @ClusterTest
    public void testInSyncReplicasCompletesWhenTheStalledFollowerLeavesTheIsr() throws Exception {
        try (Admin admin = cluster.admin()) {
            createTopic(admin, Map.of());
            produce(100, "all");
            int leader = describe(admin).leader().id();
            int follower = followerOf(admin, leader);
            stopFetching(follower);
            // The follower falls behind but is still in the ISR when the request arrives.
            produce(10, "1");

            assertEquals(DELETE_OFFSET, deleteRecords(admin, DeleteRecordsAcks.IN_SYNC_REPLICAS, 60000));
            assertEquals(0, logStartOffset(follower));
        }
    }

    @ClusterTest
    public void testInSyncReplicasFailsWithoutDeletingBelowMinIsr() throws Exception {
        try (Admin admin = cluster.admin()) {
            Stalled stalled = stallFollowerOutsideTheIsr(admin, Map.of(TopicConfig.MIN_IN_SYNC_REPLICAS_CONFIG, "3"));

            ExecutionException e = assertThrows(ExecutionException.class,
                () -> deleteRecords(admin, DeleteRecordsAcks.IN_SYNC_REPLICAS, 3000));
            // NOT_ENOUGH_REPLICAS is retriable, so the admin client retries until the timeout.
            assertInstanceOf(TimeoutException.class, e.getCause());
            assertEquals(0, logStartOffset(stalled.leader));
        }
    }

    @ClusterTest
    public void testLeaderDoesNotWaitForFollowers() throws Exception {
        try (Admin admin = cluster.admin()) {
            createTopic(admin, Map.of());
            produce(100, "all");
            int leader = describe(admin).leader().id();
            int follower = followerOf(admin, leader);
            stopFetching(follower);

            long lowWatermark = deleteRecords(admin, DeleteRecordsAcks.LEADER, 60000);
            assertEquals(DELETE_OFFSET, lowWatermark);
            assertEquals(0, logStartOffset(follower));
            assertEquals(DELETE_OFFSET, logStartOffset(leader));
            // The stalled follower is still in the ISR.
            assertTrue(ids(describe(admin).isr()).contains(follower));
        }
    }

    @ClusterTest(serverProperties = {
        @ClusterConfigProperty(key = ServerConfigs.UNSTABLE_API_VERSIONS_ENABLE_CONFIG, value = "false")
    })
    public void testBrokerWithoutV3() throws Exception {
        try (Admin admin = cluster.admin()) {
            createTopic(admin, Map.of());
            produce(100, "all");

            for (DeleteRecordsAcks acks : List.of(DeleteRecordsAcks.IN_SYNC_REPLICAS, DeleteRecordsAcks.LEADER)) {
                ExecutionException e = assertThrows(ExecutionException.class, () -> deleteRecords(admin, acks, 5000));
                assertInstanceOf(UnsupportedVersionException.class, e.getCause());
            }
            assertEquals(0, logStartOffset(describe(admin).leader().id()));
            assertEquals(DELETE_OFFSET, deleteRecords(admin, DeleteRecordsAcks.ALL_LIVE_REPLICAS, 5000));
        }
    }

    private record Stalled(int leader, int follower, List<Integer> isr) { }

    /**
     * Stop a follower from fetching while its broker stays up, and wait until it drops out of the ISR.
     */
    private Stalled stallFollowerOutsideTheIsr(Admin admin, Map<String, String> topicConfigs) throws Exception {
        createTopic(admin, topicConfigs);
        produce(100, "all");
        int leader = describe(admin).leader().id();
        int follower = followerOf(admin, leader);
        stopFetching(follower);
        // A follower is only removed from the ISR once it falls behind the leader's log end offset.
        produce(10, "1");
        TestUtils.waitForCondition(() -> !ids(describe(admin).isr()).contains(follower), 60000,
            "the stalled follower did not drop out of the ISR");
        return new Stalled(leader, follower, ids(describe(admin).isr()));
    }

    private void createTopic(Admin admin, Map<String, String> configs) throws Exception {
        admin.createTopics(List.of(new NewTopic(TOPIC, Map.of(0, List.of(0, 1, 2))).configs(configs))).all().get();
        TestUtils.waitForCondition(() -> describe(admin).isr().size() == 3, 60000, "ISR did not reach 3");
    }

    private void stopFetching(int brokerId) {
        cluster.brokers().get(brokerId).replicaManager().replicaFetcherManager()
            .removeFetcherForPartitions(scala.jdk.javaapi.CollectionConverters.asScala(Set.of(TP)));
    }

    private static long deleteRecords(Admin admin, DeleteRecordsAcks acks, int timeoutMs) throws Exception {
        return admin.deleteRecords(Map.of(TP, RecordsToDelete.beforeOffset(DELETE_OFFSET)),
            new DeleteRecordsOptions().acks(acks).timeoutMs(timeoutMs)).lowWatermarks().get(TP).get().lowWatermark();
    }

    private void produce(int records, String acks) throws Exception {
        try (var producer = cluster.producer(Map.of(
                ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class.getName(),
                ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, StringSerializer.class.getName(),
                ProducerConfig.ACKS_CONFIG, acks))) {
            for (int i = 0; i < records; i++) {
                producer.send(new ProducerRecord<>(TOPIC, 0, null, "v" + i)).get();
            }
        }
    }

    private long logStartOffset(int brokerId) {
        return cluster.brokers().get(brokerId).replicaManager().getPartitionOrException(TP).localLogOrException().logStartOffset();
    }

    private static int followerOf(Admin admin, int leader) throws Exception {
        return ids(describe(admin).replicas()).stream().filter(id -> id != leader).findFirst().orElseThrow();
    }

    private static TopicPartitionInfo describe(Admin admin) throws Exception {
        return admin.describeTopics(List.of(TOPIC)).allTopicNames().get().get(TOPIC).partitions().get(0);
    }

    private static List<Integer> ids(List<Node> nodes) {
        return nodes.stream().map(Node::id).toList();
    }
}
