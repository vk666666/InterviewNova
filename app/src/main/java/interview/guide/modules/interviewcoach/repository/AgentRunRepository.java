package interview.guide.modules.interviewcoach.repository;

import interview.guide.modules.interviewcoach.model.AgentRunEntity;
import jakarta.persistence.LockModeType;
import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface AgentRunRepository extends JpaRepository<AgentRunEntity, Long> {

  @Lock(LockModeType.PESSIMISTIC_WRITE)
  @Query("select r from AgentRunEntity r where r.id = :id")
  Optional<AgentRunEntity> lockById(@Param("id") Long id);

  Optional<AgentRunEntity> findByIdAndUserIdAndKind(Long id, Long userId, String kind);

  List<AgentRunEntity> findByUserIdAndKindOrderByStartedAtDescIdDesc(Long userId, String kind);

  List<AgentRunEntity> findByUserIdAndKindAndTargetTypeAndTargetIdOrderByStartedAtDescIdDesc(
      Long userId, String kind, String targetType, String targetId);
}
