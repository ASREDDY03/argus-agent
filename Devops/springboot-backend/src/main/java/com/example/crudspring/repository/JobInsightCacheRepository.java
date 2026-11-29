package com.example.crudspring.repository;

import com.example.crudspring.models.JobInsightCache;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

@Repository
public interface JobInsightCacheRepository extends JpaRepository<JobInsightCache, String> {
}
