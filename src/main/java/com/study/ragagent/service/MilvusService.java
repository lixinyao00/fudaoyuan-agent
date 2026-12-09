package com.study.ragagent.service;

import io.milvus.client.MilvusServiceClient;
import io.milvus.common.clientenum.ConsistencyLevelEnum;
import io.milvus.grpc.DataType;
import io.milvus.grpc.MutationResult;
import io.milvus.grpc.SearchResults;
import io.milvus.param.*;
import io.milvus.param.collection.*;
import io.milvus.param.dml.DeleteParam;
import io.milvus.param.dml.InsertParam;
import io.milvus.param.dml.SearchParam;
import io.milvus.param.index.CreateIndexParam;
import io.milvus.response.SearchResultsWrapper;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;

@Slf4j
@Service
public class MilvusService {

    @Value("${milvus.enabled:false}")
    private boolean enabled;

    @Value("${milvus.host}")
    private String host;

    @Value("${milvus.port}")
    private int port;

    @Value("${milvus.collection-name}")
    private String collectionName;

    @Value("${milvus.dimension}")
    private int dimension;

    private MilvusServiceClient client;

    @PostConstruct
    public void init() {
        if (!enabled) {
            log.info("Milvus 已关闭，使用关键词检索");
            return;
        }

        try {
            client = new MilvusServiceClient(
                    ConnectParam.newBuilder()
                            .withHost(host)
                            .withPort(port)
                            .withConnectTimeout(2, TimeUnit.SECONDS)
                            .withRpcDeadline(3, TimeUnit.SECONDS)
                            .build()
            );
            createCollectionIfNotExists();
            log.info("Milvus 连接成功");
        } catch (Exception e) {
            log.warn("Milvus 未就绪，使用关键词检索（{}）", e.getClass().getSimpleName());
            close();
        }
    }

    @PreDestroy
    void close() {
        if (client == null) return;
        try {
            client.close(1);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            client = null;
        }
    }

    public boolean isReady() {
        return enabled && client != null;
    }

    private void createCollectionIfNotExists() {
        R<Boolean> has = client.withRetry(1).hasCollection(
                HasCollectionParam.newBuilder()
                        .withCollectionName(collectionName)
                        .build()
        );
        requireSuccess(has);
        if (Boolean.TRUE.equals(has.getData())) {
            requireSuccess(client.withRetry(1).loadCollection(
                    LoadCollectionParam.newBuilder()
                            .withCollectionName(collectionName)
                            .build()
            ));
            return;
        }

        FieldType idField = FieldType.newBuilder()
                .withName("id")
                .withDataType(DataType.Int64)
                .withPrimaryKey(true)
                .withAutoID(true)
                .build();

        FieldType vectorField = FieldType.newBuilder()
                .withName("vector")
                .withDataType(DataType.FloatVector)
                .withDimension(dimension)
                .build();

        FieldType chunkIdField = FieldType.newBuilder()
                .withName("chunk_id")
                .withDataType(DataType.Int64)
                .build();

        requireSuccess(client.withRetry(1).createCollection(
                CreateCollectionParam.newBuilder()
                        .withCollectionName(collectionName)
                        .addFieldType(idField)
                        .addFieldType(vectorField)
                        .addFieldType(chunkIdField)
                        .build()
        ));

        requireSuccess(client.withRetry(1).createIndex(
                CreateIndexParam.newBuilder()
                        .withCollectionName(collectionName)
                        .withFieldName("vector")
                        .withIndexType(IndexType.HNSW)
                        .withMetricType(MetricType.COSINE)
                        .withExtraParam("{\"M\":16,\"efConstruction\":256}")
                        .build()
        ));

        requireSuccess(client.withRetry(1).loadCollection(
                LoadCollectionParam.newBuilder()
                        .withCollectionName(collectionName)
                        .build()
        ));
    }

    private static void requireSuccess(R<?> result) {
        if (result.getStatus() != R.Status.Success.getCode()) {
            throw new IllegalStateException("Milvus RPC 状态 " + result.getStatus());
        }
    }

    public void insert(long chunkId, float[] vector) {
        if (!isReady()) {
            throw new IllegalStateException("Milvus 未就绪");
        }

        List<Long> chunkIds = Collections.singletonList(chunkId);
        List<List<Float>> vectors = Collections.singletonList(toFloatList(vector));

        List<InsertParam.Field> fields = new ArrayList<>();
        fields.add(new InsertParam.Field("chunk_id", chunkIds));
        fields.add(new InsertParam.Field("vector", vectors));

        R<MutationResult> result = client.withRetry(1).insert(
                InsertParam.newBuilder()
                        .withCollectionName(collectionName)
                        .withFields(fields)
                        .build()
        );
        if (result.getStatus() != R.Status.Success.getCode()) {
            throw new RuntimeException("Milvus 插入失败: " + result.getMessage());
        }
    }

    public List<Long> search(float[] queryVector, int topK) {
        if (!isReady()) {
            return Collections.emptyList();
        }

        List<List<Float>> vectors = Collections.singletonList(toFloatList(queryVector));

        R<SearchResults> response = client.withRetry(1).search(
                SearchParam.newBuilder()
                        .withCollectionName(collectionName)
                        .withMetricType(MetricType.COSINE)
                        .withOutFields(Collections.singletonList("chunk_id"))
                        .withTopK(topK)
                        .withVectors(vectors)
                        .withVectorFieldName("vector")
                        .withConsistencyLevel(ConsistencyLevelEnum.BOUNDED)
                        .withParams("{\"ef\":64}")
                        .build()
        );

        if (response.getStatus() != R.Status.Success.getCode()) {
            throw new RuntimeException("Milvus 搜索失败: " + response.getMessage());
        }

        SearchResultsWrapper wrapper = new SearchResultsWrapper(response.getData().getResults());
        List<Long> chunkIds = new ArrayList<>();
        List<SearchResultsWrapper.IDScore> scores = wrapper.getIDScore(0);
        for (SearchResultsWrapper.IDScore score : scores) {
            Object chunkId = score.get("chunk_id");
            if (chunkId instanceof Number) {
                chunkIds.add(((Number) chunkId).longValue());
            }
        }
        return chunkIds;
    }

    public void deleteByChunkId(long chunkId) {
        if (!isReady()) {
            return;
        }
        client.withRetry(1).delete(
                DeleteParam.newBuilder()
                        .withCollectionName(collectionName)
                        .withExpr("chunk_id == " + chunkId)
                        .build()
        );
    }

    private List<Float> toFloatList(float[] vector) {
        List<Float> list = new ArrayList<>(vector.length);
        for (float v : vector) {
            list.add(v);
        }
        return list;
    }
}
