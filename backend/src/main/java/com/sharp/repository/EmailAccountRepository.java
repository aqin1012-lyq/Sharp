package com.sharp.repository;

import com.sharp.entity.EmailAccount;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;

import java.util.List;
import java.util.Optional;

public interface EmailAccountRepository extends JpaRepository<EmailAccount, Long> {

    @Query("SELECT e FROM EmailAccount e WHERE " +
            "(:emailType IS NULL OR :emailType = '' " +
            " OR (:emailType = 'other' AND e.emailType NOT IN ('gmail', '012e', 'outlook')) " +
            " OR (:emailType <> 'other' AND e.emailType = :emailType)) AND " +
            "(:keyword IS NULL OR :keyword = '' OR e.email LIKE %:keyword% OR e.recoveryEmail LIKE %:keyword% OR e.uuid LIKE %:keyword%) " +
            "ORDER BY e.id DESC")
    Page<EmailAccount> search(@Param("emailType") String emailType,
                              @Param("keyword") String keyword,
                              Pageable pageable);

    @Query("SELECT e.id AS id, e.email AS email FROM EmailAccount e WHERE LOWER(TRIM(e.emailType)) = 'gmail' " +
            "AND e.email IS NOT NULL AND (:keyword = '' OR e.email LIKE %:keyword%) ORDER BY e.id DESC")
    List<GmailAccountMetadata> searchGmailMetadata(@Param("keyword") String keyword, Pageable pageable);

    @Query("SELECT e.id AS id, e.email AS email FROM EmailAccount e WHERE e.id = :id " +
            "AND LOWER(TRIM(e.emailType)) = 'gmail'")
    Optional<GmailAccountMetadata> findGmailMetadata(@Param("id") Long id);

    @Query("SELECT e.id AS id, e.email AS email FROM EmailAccount e WHERE LOWER(TRIM(e.emailType)) = 'gmail' " +
            "AND LOWER(TRIM(e.email)) = :email ORDER BY e.id DESC")
    List<GmailAccountMetadata> findGmailMetadataByEmail(@Param("email") String email);

    interface GmailAccountMetadata {
        Long getId();
        String getEmail();
    }

    /** 按地址找账号（Apple 倒推接码用：转发邮箱 → 已录入账号）。 */
    java.util.Optional<EmailAccount> findFirstByEmailIgnoreCase(String email);

    /** 按录入人分组统计条数，多到少排序；返回 [createdBy, count]。 */
    @Query("SELECT e.createdBy, COUNT(e) FROM EmailAccount e GROUP BY e.createdBy ORDER BY COUNT(e) DESC")
    java.util.List<Object[]> countByCreatedBy();
}
