package com.example.crudspring.repository;

import com.example.crudspring.models.Runbook;
import org.springframework.data.jpa.repository.JpaRepository;
import java.util.List;
import java.util.Optional;

public interface RunbookRepository extends JpaRepository<Runbook, Long> {
    Optional<Runbook> findTopByJobNameOrderByGeneratedAtDesc(String jobName);
    List<Runbook> findTop5ByJobNameOrderByGeneratedAtDesc(String jobName);
}
