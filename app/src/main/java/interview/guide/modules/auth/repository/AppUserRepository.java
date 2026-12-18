package interview.guide.modules.auth.repository;

import interview.guide.modules.auth.model.AppUserEntity;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;

public interface AppUserRepository extends JpaRepository<AppUserEntity, Long> {

  Optional<AppUserEntity> findByUsername(String username);

  boolean existsByUsername(String username);
}