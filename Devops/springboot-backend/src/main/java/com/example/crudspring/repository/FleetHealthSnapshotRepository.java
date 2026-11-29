package com.example.crudspring.repository;

import com.example.crudspring.models.FleetHealthSnapshot;
import org.springframework.data.jpa.repository.JpaRepository;
import java.util.List;
import java.util.Optional;

public interface FleetHealthSnapshotRepository extends JpaRepository<FleetHealthSnapshot, Long> {
    List<FleetHealthSnapshot> findTop30ByOrderByRecordedAtAsc();
    Optional<FleetHealthSnapshot> findTopByOrderByRecordedAtDesc();
}
