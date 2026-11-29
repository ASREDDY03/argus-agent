package com.example.crudspring.repository;

import com.example.crudspring.models.JobInsightHistory;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

@Repository
public interface JobInsightHistoryRepository extends JpaRepository<JobInsightHistory, Long> {

    List<JobInsightHistory> findTop10ByJobNameOrderByRecordedAtDesc(String jobName);

    long countByJobName(String jobName);

    /** Deletes oldest entries beyond the 10-entry cap. */
    @Modifying
    @Transactional
    @Query(value = """
        DELETE FROM job_insight_history
        WHERE job_name = :jobName
          AND id NOT IN (
              SELECT id FROM (
                  SELECT id FROM job_insight_history
                  WHERE job_name = :jobName
                  ORDER BY recorded_at DESC
                  LIMIT 10
              ) sub
          )
        """, nativeQuery = true)
    void pruneOldEntries(@Param("jobName") String jobName);
}
