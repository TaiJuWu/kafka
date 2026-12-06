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
import org.apache.kafka.clients.admin.ListOffsetsOptions;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.admin.OffsetSpec;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.Node;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.TopicPartitionInfo;
import org.apache.kafka.common.config.TopicConfig;
import org.apache.kafka.common.IsolationLevel;
import org.apache.kafka.common.message.ListOffsetsRequestData.ListOffsetsPartition;
import org.apache.kafka.common.message.ListOffsetsRequestData.ListOffsetsTopic;
import org.apache.kafka.common.message.ListOffsetsResponseData.ListOffsetsPartitionResponse;
import org.apache.kafka.common.protocol.ApiKeys;
import org.apache.kafka.common.protocol.Errors;
import org.apache.kafka.common.requests.ListOffsetsRequest;
import org.apache.kafka.common.requests.ListOffsetsResponse;
import org.apache.kafka.common.serialization.StringSerializer;
import org.apache.kafka.common.test.ClusterInstance;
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
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The leader starts a new epoch while the ISR is below min.insync.replicas and its log end offset is above the high
 * watermark. ListOffsets(latest) returns OFFSET_NOT_AVAILABLE until the high watermark reaches the start offset of the
 * epoch, but the high watermark cannot advance while the ISR is below min.insync.replicas, so ListOffsets(latest)
 * fails until enough replicas rejoin the ISR.
 */
@ClusterTestDefaults(
    types = {Type.KRAFT},
    // The partition is on brokers 0-2; broker 3 stays up so that the admin client can reach the cluster.
    brokers = 4
)
public class HighWatermarkUnderMinIsrIntegrationTest {
    private static final String TOPIC = "hw-under-min-isr";
    private static final TopicPartition TP = new TopicPartition(TOPIC, 0);
    private static final int COMMITTED = 100;
    private static final int UNCOMMITTED = 10;

    private final ClusterInstance cluster;

    HighWatermarkUnderMinIsrIntegrationTest(ClusterInstance cluster) {
        this.cluster = cluster;
    }

    @ClusterTest
    @Timeout(180)
    public void testListOffsetsFailsUntilTheIsrReachesMinIsr() throws Exception {
        try (Admin admin = cluster.admin()) {
            admin.createTopics(List.of(new NewTopic(TOPIC, Map.of(0, List.of(0, 1, 2)))
                .configs(Map.of(TopicConfig.MIN_IN_SYNC_REPLICAS_CONFIG, "2")))).all().get();
            TestUtils.waitForCondition(() -> describe(admin).isr().size() == 3, 60000, "ISR did not reach 3");
            int leader = describe(admin).leader().id();
            List<Integer> followers = new ArrayList<>(List.of(0, 1, 2));
            followers.remove(Integer.valueOf(leader));

            produce(COMMITTED, "all");
            assertEquals(COMMITTED, latestOffset(admin, 10000));

            // Shrink the ISR to the leader alone, then write records that cannot be committed.
            for (int id : followers) {
                cluster.shutdownBroker(id);
            }
            TestUtils.waitForCondition(() -> ids(describe(admin).isr()).equals(List.of(leader)), 60000,
                "the ISR did not shrink to the leader");
            produce(UNCOMMITTED, "1");
            assertEquals(COMMITTED, highWatermark(leader));

            // Restart the leader: it leads again in a new epoch that starts at its log end offset, above the high watermark.
            int oldEpoch = leaderEpoch(leader);
            cluster.shutdownBroker(leader);
            cluster.startBroker(leader);
            TestUtils.waitForCondition(() -> {
                Node current = describe(admin).leader();
                return current != null && current.id() == leader && leaderEpoch(leader) > oldEpoch;
            }, 60000, "the leader did not come back in a new epoch");

            // Ask the leader directly: the admin client retries OFFSET_NOT_AVAILABLE and only reports a timeout.
            List<String> results = new ArrayList<>();
            long deadline = System.currentTimeMillis() + 15000;
            while (System.currentTimeMillis() < deadline) {
                results.add(listLatestOffsetOnLeader(leader));
                Thread.sleep(100);
            }
            long hwWhileUnderMinIsr = highWatermark(leader);
            long leo = logEndOffset(leader);
            System.out.println("[HW-UNDER-MIN-ISR] leader=" + leader + " epoch " + oldEpoch + "->" + leaderEpoch(leader)
                + " HW=" + hwWhileUnderMinIsr + " LEO=" + leo + " ListOffsets over 15s: " + summarize(results));

            assertEquals(COMMITTED, hwWhileUnderMinIsr, "the high watermark must not advance while the ISR is below min ISR");
            assertEquals(COMMITTED + UNCOMMITTED, leo);
            assertTrue(!results.isEmpty() && results.stream().allMatch(Errors.OFFSET_NOT_AVAILABLE.name()::equals),
                "ListOffsets(latest) is expected to fail with OFFSET_NOT_AVAILABLE, but got " + summarize(results));

            // One follower rejoins: the ISR reaches min ISR, the high watermark advances and ListOffsets works again.
            long startMs = System.currentTimeMillis();
            cluster.startBroker(followers.get(0));
            TestUtils.waitForCondition(() -> {
                try {
                    return latestOffset(admin, 1000) == COMMITTED + UNCOMMITTED;
                } catch (Exception e) {
                    return false;
                }
            }, 60000, "ListOffsets did not recover after the ISR reached min ISR");
            System.out.println("[HW-UNDER-MIN-ISR] ListOffsets recovered " + (System.currentTimeMillis() - startMs)
                + " ms after starting follower " + followers.get(0) + ", isr=" + ids(describe(admin).isr()));
        }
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

    private int leaderEpoch(int brokerId) {
        return cluster.brokers().get(brokerId).replicaManager().getPartitionOrException(TP).getLeaderEpoch();
    }

    private long highWatermark(int brokerId) {
        return cluster.brokers().get(brokerId).replicaManager().getPartitionOrException(TP).localLogOrException().highWatermark();
    }

    private long logEndOffset(int brokerId) {
        return cluster.brokers().get(brokerId).replicaManager().getPartitionOrException(TP).localLogOrException().logEndOffset();
    }

    private static long latestOffset(Admin admin, int timeoutMs) throws Exception {
        return admin.listOffsets(Map.of(TP, OffsetSpec.latest()), new ListOffsetsOptions().timeoutMs(timeoutMs))
            .partitionResult(TP).get().offset();
    }

    /** Send ListOffsets(latest) to the leader and return the error name, or the offset if there is no error. */
    private String listLatestOffsetOnLeader(int leader) throws Exception {
        ListOffsetsRequest request = ListOffsetsRequest.Builder.forConsumer(IsolationLevel.READ_UNCOMMITTED)
            .setTargetTimes(List.of(new ListOffsetsTopic().setName(TOPIC).setPartitions(List.of(
                new ListOffsetsPartition().setPartitionIndex(0).setTimestamp(ListOffsetsRequest.LATEST_TIMESTAMP)))))
            .build(ApiKeys.LIST_OFFSETS.latestVersion());
        int port = cluster.brokers().get(leader).socketServer().boundPort(cluster.clientListener());
        ListOffsetsResponse response = IntegrationTestUtils.connectAndReceive(request, port);
        ListOffsetsPartitionResponse partition = response.topics().get(0).partitions().get(0);
        Errors error = Errors.forCode(partition.errorCode());
        return error == Errors.NONE ? "offset " + partition.offset() : error.name();
    }

    private static String summarize(List<String> results) {
        return results.stream().collect(Collectors.groupingBy(r -> r, Collectors.counting())).toString();
    }

    private static TopicPartitionInfo describe(Admin admin) throws Exception {
        return admin.describeTopics(List.of(TOPIC)).allTopicNames().get().get(TOPIC).partitions().get(0);
    }

    private static List<Integer> ids(List<Node> nodes) {
        return nodes.stream().map(Node::id).collect(Collectors.toList());
    }
}
