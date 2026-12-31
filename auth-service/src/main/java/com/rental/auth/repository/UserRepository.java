package com.rental.auth.repository;

import com.rental.auth.dto.response.CustomerDisplayName;
import com.rental.auth.entity.AppUser;
import com.rental.auth.enums.Role;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface UserRepository extends JpaRepository<AppUser, UUID> {
    Optional<AppUser> findByUsernameIgnoreCase(String username);
    Optional<AppUser> findByEmailIgnoreCase(String email);
    Optional<AppUser> findByGoogleSub(String googleSub);
    boolean existsByUsernameIgnoreCase(String username);
    boolean existsByEmailIgnoreCase(String email);
    List<AppUser> findAllByRole(Role role);
    long countByRole(Role role);

    @Query("""
            SELECT new com.rental.auth.dto.response.CustomerDisplayName(u.id, u.fullName)
            FROM AppUser u WHERE u.id IN :ids AND u.role IN :roles
            """)
    List<CustomerDisplayName> findCustomerDisplayNames(@Param("ids") Collection<UUID> ids,
                                                      @Param("roles") Collection<Role> roles);
}
