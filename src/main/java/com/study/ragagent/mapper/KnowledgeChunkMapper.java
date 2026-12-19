package com.study.ragagent.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.study.ragagent.domain.entity.KnowledgeChunk;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

@Mapper
public interface KnowledgeChunkMapper extends BaseMapper<KnowledgeChunk> {

    @Select("""
            <script>
            SELECT ranked.* FROM (
              SELECT kc.*, (
                <foreach collection='keywords' item='kw' separator=' + '>
                  CASE WHEN kc.content LIKE CONCAT('%', #{kw}, '%') THEN 1 ELSE 0 END
                </foreach>
              ) AS term_matches
              FROM knowledge_chunk kc JOIN document d ON d.id = kc.document_id
              WHERE d.status = 'COMPLETED'
              <if test="documentId != null">AND d.id = #{documentId}</if>
            ) ranked
            WHERE ranked.term_matches > 0
            ORDER BY ranked.term_matches DESC, ranked.id
            LIMIT #{limit}
            </script>
            """)
    List<KnowledgeChunk> searchByKeywords(@Param("keywords") List<String> keywords, @Param("limit") int limit,
                                          @Param("documentId") Long documentId);

    @Select("""
            <script>
            SELECT kc.* FROM knowledge_chunk kc JOIN document d ON d.id = kc.document_id
            WHERE d.status = 'COMPLETED'
            <if test="documentId != null">AND d.id = #{documentId}</if>
            AND kc.id IN
            <foreach collection='ids' item='id' open='(' separator=',' close=')'>#{id}</foreach>
            </script>
            """)
    List<KnowledgeChunk> findCompletedChunks(@Param("ids") List<Long> ids, @Param("documentId") Long documentId);

    @Select("""
            <script>
            SELECT kc.* FROM knowledge_chunk kc JOIN document d ON d.id = kc.document_id
            WHERE d.status = 'COMPLETED' AND kc.id = #{id}
            <if test="documentId != null">AND d.id = #{documentId}</if>
            </script>
            """)
    KnowledgeChunk findCompletedChunk(@Param("id") Long id, @Param("documentId") Long documentId);
}
