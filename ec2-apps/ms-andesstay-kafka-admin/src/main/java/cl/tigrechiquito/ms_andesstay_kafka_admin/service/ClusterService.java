package cl.tigrechiquito.ms_andesstay_kafka_admin.service;

import static cl.tigrechiquito.ms_andesstay_kafka_admin.service.KafkaCalls.await;

import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.DescribeClusterResult;
import org.apache.kafka.clients.admin.ListGroupsOptions;
import org.apache.kafka.clients.admin.TopicDescription;
import org.apache.kafka.common.Node;
import org.apache.kafka.common.TopicPartitionInfo;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import cl.tigrechiquito.ms_andesstay_kafka_admin.dto.KafkaViews.Broker;
import cl.tigrechiquito.ms_andesstay_kafka_admin.dto.KafkaViews.Cluster;

/** Resumen del clúster: brokers con su carga, controlador y cuántos tópicos y grupos hay. */
@Service
public class ClusterService {

    private final Admin admin;
    private final String uiUrl;

    public ClusterService(Admin admin, @Value("${kafka-admin.ui-url}") String uiUrl) {
        this.admin = admin;
        this.uiUrl = uiUrl;
    }

    public Cluster overview() {
        DescribeClusterResult cluster = admin.describeCluster();
        Node controller = await(cluster.controller(), "El clúster");
        Set<String> topics = await(admin.listTopics().names(), "Los tópicos");   // sin los internos
        Collection<TopicDescription> descriptions = topics.isEmpty() ? List.of()
                : await(admin.describeTopics(topics).allTopicNames(), "Los tópicos").values();
        List<TopicPartitionInfo> partitions = descriptions.stream().flatMap(t -> t.partitions().stream()).toList();
        Map<Integer, Long> leaders = count(partitions.stream().filter(p -> p.leader() != null).map(p -> p.leader().id()).toList());
        Map<Integer, Long> replicas = count(partitions.stream().flatMap(p -> p.replicas().stream()).map(Node::id).toList());

        List<Broker> brokers = await(cluster.nodes(), "El clúster").stream()
                .sorted(Comparator.comparingInt(Node::id))
                .map(n -> new Broker(n.id(), n.host(), n.port(), controller != null && controller.id() == n.id(),
                        leaders.getOrDefault(n.id(), 0L).intValue(), replicas.getOrDefault(n.id(), 0L).intValue()))
                .toList();
        int groups = await(admin.listGroups(ListGroupsOptions.forConsumerGroups()).all(), "Los grupos").size();
        return new Cluster(await(cluster.clusterId(), "El clúster"), brokers, topics.size(), groups, uiUrl);
    }

    private static Map<Integer, Long> count(List<Integer> ids) {
        return ids.stream().collect(Collectors.groupingBy(Function.identity(), Collectors.counting()));
    }
}
