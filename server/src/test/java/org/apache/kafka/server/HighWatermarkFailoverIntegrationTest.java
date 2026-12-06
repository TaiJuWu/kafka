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
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.admin.OffsetSpec;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.Node;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.TopicPartitionInfo;
import org.apache.kafka.common.serialization.StringSerializer;
import org.apache.kafka.common.test.ClusterInstance;
import org.apache.kafka.common.test.api.ClusterConfigProperty;
import org.apache.kafka.common.test.api.ClusterTest;
import org.apache.kafka.common.test.api.ClusterTestDefaults;
import org.apache.kafka.common.test.api.Type;
import org.apache.kafka.server.config.ReplicationConfigs;
import org.apache.kafka.test.TestUtils;

import org.junit.jupiter.api.Timeout;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A follower learns the high watermark from the next fetch response of the leader, so it lags behind the leader.
 * When the leader changes, the new leader starts with this lagging high watermark: on the broker the high watermark
 * goes backward. Clients must not see it: ListOffsets(latest) returns OFFSET_NOT_AVAILABLE until the new leader's
 * high watermark reaches the start offset of its epoch, and the admin client retries.
 */
@ClusterTestDefaults(
    types = {Type.KRAFT},
    brokers = 3,
    serverProperties = {
        // Keep the followers' fetch requests in purgatory, so the advanced high watermark does not reach them.
        @ClusterConfigProperty(key = ReplicationConfigs.REPLICA_FETCH_WAIT_MAX_MS_CONFIG, value = "10000")
    }
)
public class HighWatermarkFailoverIntegrationTest {
    private static final String TOPIC = "hw-failover";
    private static final TopicPartition TP = new TopicPartition(TOPIC, 0);
    private static final int RECORDS = 100;

    private final ClusterInstance cluster;

    HighWatermarkFailoverIntegrationTest(ClusterInstance cluster) {
        this.cluster = cluster;
    }

    @ClusterTest
    @Timeout(120)
    public void testHighWatermarkGoesBackwardOnTheBrokerButNotForClients() throws Exception {
        try (Admin admin = cluster.admin()) {
            admin.createTopics(List.of(new NewTopic(TOPIC, Map.of(0, List.of(0, 1, 2))))).all().get();
            TestUtils.waitForCondition(() -> describe(admin).isr().size() == 3, 60000, "ISR did not reach 3");
            int oldLeader = describe(admin).leader().id();
            int oldEpoch = cluster.brokers().get(oldLeader).replicaManager().getPartitionOrException(TP).getLeaderEpoch();

            try (var producer = cluster.producer(Map.of(
                    ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class.getName(),
                    ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, StringSerializer.class.getName(),
                    ProducerConfig.ACKS_CONFIG, "all"))) {
                for (int i = 0; i < RECORDS; i++) {
                    producer.send(new ProducerRecord<>(TOPIC, 0, null, "v" + i)).get();
                }
            }
            assertEquals(RECORDS, highWatermark(oldLeader));
            StringBuilder followerHws = new StringBuilder();
            for (int id = 0; id < 3; id++) {
                if (id != oldLeader) followerHws.append(" ").append(id).append("=").append(highWatermark(id));
            }

            // Sample the high watermark of whichever replica leads in a newer epoch, and the latest offset that
            // ListOffsets returns, while the old leader shuts down.
            AtomicBoolean running = new AtomicBoolean(true);
            AtomicLong minNewLeaderHw = new AtomicLong(Long.MAX_VALUE);
            List<Long> listedOffsets = new CopyOnWriteArrayList<>();
            Thread brokerSampler = loop(running, () -> sampleNewLeaderHighWatermark(oldLeader, oldEpoch, minNewLeaderHw));
            Thread clientSampler = loop(running, () -> listedOffsets.add(
                admin.listOffsets(Map.of(TP, OffsetSpec.latest())).partitionResult(TP).get().offset()));

            cluster.shutdownBroker(oldLeader);
            TestUtils.waitForCondition(() -> {
                Node leader = describe(admin).leader();
                return leader != null && leader.id() != oldLeader && highWatermark(leader.id()) == RECORDS;
            }, 60000, "the new leader did not catch up its high watermark");
            Thread.sleep(500);
            running.set(false);
            brokerSampler.join();
            clientSampler.join();

            int newLeader = describe(admin).leader().id();
            long minListed = listedOffsets.stream().mapToLong(Long::longValue).min().orElse(-1);
            System.out.println("[HW-FAILOVER] old leader=" + oldLeader + " follower HWs before failover:" + followerHws
                + " new leader=" + newLeader + " min HW of the new leader=" + minNewLeaderHw.get()
                + " ListOffsets results=" + listedOffsets.size() + " min listed=" + minListed);

            assertTrue(minNewLeaderHw.get() < RECORDS,
                "the new leader is expected to start with a lagging high watermark, but it was " + minNewLeaderHw.get());
            assertEquals(RECORDS, minListed, "ListOffsets must never return an offset below the old high watermark");
        }
    }

    private interface Sample {
        void run() throws Exception;
    }

    /** Run the sample repeatedly in a new thread until running is false; failed samples are skipped. */
    private static Thread loop(AtomicBoolean running, Sample sample) {
        Thread thread = new Thread(() -> {
            while (running.get()) {
                try {
                    sample.run();
                } catch (Exception e) {
                    // the partition is not ready on this broker yet, or the admin client gave up; try again
                }
            }
        });
        thread.start();
        return thread;
    }

    /** Record the high watermark of the replicas that lead the partition in an epoch after the old leader's. */
    private void sampleNewLeaderHighWatermark(int oldLeader, int oldEpoch, AtomicLong minHighWatermark) {
        for (int id = 0; id < 3; id++) {
            if (id == oldLeader) continue;
            var partition = cluster.brokers().get(id).replicaManager().getPartitionOrException(TP);
            if (partition.isLeader() && partition.getLeaderEpoch() > oldEpoch) {
                minHighWatermark.accumulateAndGet(partition.localLogOrException().highWatermark(), Math::min);
            }
        }
    }

    private long highWatermark(int brokerId) {
        return cluster.brokers().get(brokerId).replicaManager().getPartitionOrException(TP).localLogOrException().highWatermark();
    }

    private static TopicPartitionInfo describe(Admin admin) throws Exception {
        return admin.describeTopics(List.of(TOPIC)).allTopicNames().get().get(TOPIC).partitions().get(0);
    }
}
