package com.example.crudspring.repository;

import com.example.crudspring.models.StageRecord;
import org.springframework.data.jpa.repository.JpaRepository;
import java.util.List;

public interface StageRecordRepository extends JpaRepository<StageRecord, Long> {
    List<StageRecord> findByJobNameOrderByBuildNumberAsc(String jobName);
    boolean existsByJobNameAndBuildNumberAndStageName(String jobName, Integer buildNumber, String stageName);
}
