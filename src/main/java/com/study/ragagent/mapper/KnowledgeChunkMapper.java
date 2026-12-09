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
            SELECT kc.* FROM knowledge_chunk kc JOIN document d ON d.id = kc.document_id
            WHERE d.status = 'COMPLETED'
            <if test="documentId != null">AND d.id = #{documentId}</if>
            AND (
            <foreach collection='keywords' item='kw' separator=' AND '>
              content LIKE CONCAT('%', #{kw}, '%')
            </foreach>
            )
            ORDER BY kc.id
            LIMIT #{limit}
            </script>
            """)
    List<KnowledgeChunk> searchByAllKeywords(@Param("keywords") List<String> keywords, @Param("limit") int limit,
                                               @Param("documentId") Long documentId);

    @Select("""
            <script>
            SELECT kc.* FROM knowledge_chunk kc JOIN document d ON d.id = kc.document_id
            WHERE d.status = 'COMPLETED'
            <if test="documentId != null">AND d.id = #{documentId}</if>
            AND (
            <foreach collection='keywords' item='kw' separator=' OR '>
              content LIKE CONCAT('%', #{kw}, '%')
            </foreach>
            )
            ORDER BY kc.id
            LIMIT #{limit}
            </script>
            """)
    List<KnowledgeChunk> searchByAnyKeyword(@Param("keywords") List<String> keywords, @Param("limit") int limit,
                                               @Param("documentId") Long documentId);
    @Select("""
            <script>
            SELECT kc.* FROM knowledge_chunk kc JOIN document d ON d.id = kc.document_id
            WHERE d.status = 'COMPLETED' AND kc.id = #{id}
            <if test="documentId != null">AND d.id = #{documentId}</if>
            </script>
            """)
    KnowledgeChunk findCompletedChunk(@Param("id") Long id, @Param("documentId") Long documentId);
}
