package com.jdr1128.shopping.domain.member.repository;

import com.jdr1128.shopping.domain.member.entity.Member;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;

public interface MemberRepository extends JpaRepository<Member, Long> {

    Optional<Member> findByLoginId(String LoginId);

    Optional<Member> findByLoginIdAndIsDeletedFalse(String LoginId);

    @org.springframework.data.jpa.repository.Modifying
    @org.springframework.data.jpa.repository.Query("""
            update Member m set m.password = :replacement, m.updateAt = LOCAL DATETIME
            where m.memberId = :id and m.password = :previous and m.isDeleted = false
            """)
    int replacePassword(Long id, String previous, String replacement);

    Optional<Member> findByEmail(String email);

    boolean existsByLoginId(String loginId);

    boolean existsByEmail(String email);

}
