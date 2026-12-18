package interview.guide.modules.interviewcoach.repository;

import interview.guide.modules.interviewcoach.model.AgentStepEntity;
import java.util.Collection;
import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;

public interface AgentStepRepository extends JpaRepository<AgentStepEntity, Long> {

  List<AgentStepEntity> findByRunIdInOrderByRunIdAscStepIndexAsc(Collection<Long> runIds);
}
