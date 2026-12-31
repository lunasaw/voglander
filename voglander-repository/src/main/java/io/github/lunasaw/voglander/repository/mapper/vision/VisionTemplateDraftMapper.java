package io.github.lunasaw.voglander.repository.mapper.vision;

import java.time.LocalDateTime;
import java.util.List;

import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

/** A draft and its last successful write stay readable after publication for request replay. */
@Mapper
public interface VisionTemplateDraftMapper {
    record Row(String draftId, String templateId, String sourceReleaseId, String mode, int revision, int version,
               String state, String graphJson, String validationDigest, String trialJson, String trialDigest,
               String publishedReleaseId, String layoutJson) { }

    String READ = """
        SELECT draft_id,template_id,source_release_id,draft_mode,revision,version,state,
               graph_json,validation_digest,trial_json,trial_digest,published_release_id,
               (SELECT c.layout_json FROM tb_vision_template_canvas c
                WHERE c.draft_id=tb_vision_template_draft.draft_id) AS layout_json
        FROM tb_vision_template_draft WHERE owner_id=#{owner}
        """;

    @Select(READ + " AND draft_id=#{id}")
    Row get(@Param("owner") long owner, @Param("id") String id);

    @Select(READ + " AND request_digest=#{digest}")
    Row replay(@Param("owner") long owner, @Param("digest") String digest);

    @Select("""
        SELECT COUNT(*) FROM tb_vision_template_draft WHERE owner_id=#{owner} AND published_release_id IS NULL
        """)
    long count(@Param("owner") long owner);

    @Select(READ + " AND published_release_id IS NULL ORDER BY update_time DESC,draft_id DESC LIMIT #{size} OFFSET #{offset}")
    List<Row> page(@Param("owner") long owner, @Param("offset") long offset, @Param("size") int size);

    @Select("""
        SELECT CASE WHEN EXISTS (SELECT 1 FROM tb_vision_orchestration WHERE orchestration_id=#{id})
          OR EXISTS (SELECT 1 FROM tb_vision_template_draft WHERE template_id=#{id}) THEN 1 ELSE 0 END
        """)
    int occupied(@Param("id") String id);

    @Insert("""
        INSERT INTO tb_vision_template_draft(draft_id,owner_id,request_digest,template_id,source_release_id,
            draft_mode,revision,version,state,graph_json,update_time)
        VALUES (#{id},#{owner},#{digest},#{template},#{source},#{mode},#{revision},1,'DRAFT',#{graph},#{now})
        """)
    int create(@Param("owner") long owner, @Param("id") String id, @Param("digest") String digest,
        @Param("template") String template, @Param("source") String source, @Param("mode") String mode,
        @Param("revision") int revision, @Param("graph") String graph, @Param("now") LocalDateTime now);

    @Select("""
        SELECT c.layout_json FROM tb_vision_template_canvas c
        JOIN tb_vision_template_draft d ON d.draft_id=c.draft_id
        WHERE d.published_release_id=#{release} AND d.state='PUBLISHED'
        """)
    String layoutForRelease(@Param("release") String release);

    @Insert("INSERT INTO tb_vision_template_canvas(draft_id,layout_json) VALUES (#{id},#{layout})")
    int insertLayout(@Param("id") String id, @Param("layout") String layout);

    @Update("UPDATE tb_vision_template_canvas SET layout_json=#{layout} WHERE draft_id=#{id}")
    int updateLayout(@Param("id") String id, @Param("layout") String layout);

    String CAS = """
        WHERE owner_id=#{owner} AND draft_id=#{id} AND version=#{version} AND published_release_id IS NULL
        """;

    @Update("""
        UPDATE tb_vision_template_draft SET graph_json=#{graph},state='DRAFT',version=version+1,
            validation_digest=NULL,trial_json=NULL,trial_digest=NULL,update_time=#{now}
        """ + CAS)
    int save(@Param("owner") long owner, @Param("id") String id, @Param("version") int version,
        @Param("graph") String graph, @Param("now") LocalDateTime now);

    @Update("""
        UPDATE tb_vision_template_draft SET validation_digest=#{digest},state='VALIDATED',version=version+1,
            trial_json=NULL,trial_digest=NULL,update_time=#{now}
        """ + CAS)
    int validate(@Param("owner") long owner, @Param("id") String id, @Param("version") int version,
        @Param("digest") String digest, @Param("now") LocalDateTime now);

    @Update("""
        UPDATE tb_vision_template_draft SET trial_json=#{trial},trial_digest=#{digest},state=#{state},
            version=version+1,update_time=#{now}
        """ + CAS + " AND state='VALIDATED' AND validation_digest=#{validation}")
    int trial(@Param("owner") long owner, @Param("id") String id, @Param("version") int version,
        @Param("validation") String validation, @Param("trial") String trial, @Param("digest") String digest,
        @Param("state") String state, @Param("now") LocalDateTime now);

    @Update("""
        UPDATE tb_vision_template_draft SET published_release_id=#{release},state='PUBLISHED',
            version=version+1,update_time=#{now}
        """ + CAS + " AND state='TESTED' AND validation_digest=#{validation} AND trial_digest=#{trial}")
    int publish(@Param("owner") long owner, @Param("id") String id, @Param("version") int version,
        @Param("validation") String validation, @Param("trial") String trial,
        @Param("release") String release, @Param("now") LocalDateTime now);
}
