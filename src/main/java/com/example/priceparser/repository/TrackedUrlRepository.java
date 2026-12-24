package com.example.priceparser.repository;

import com.example.priceparser.model.TrackedUrl;
import org.springframework.data.jpa.repository.JpaRepository;

import com.example.priceparser.model.ParseStatus;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

public interface TrackedUrlRepository extends JpaRepository<TrackedUrl, Long> {

    Optional<TrackedUrl> findByUrl(String url);

    boolean existsByUrl(String url);

    @Query("select t.url from TrackedUrl t where t.url in :urls")
    List<String> findRegisteredUrls(@Param("urls") Collection<String> urls);

    // Обновление без предварительной загрузки сущности и отдельного dirty checking.
    @Modifying
    @Query("update TrackedUrl t set t.lastStatus = :status, t.lastError = :error, t.lastCheckedAt = :checkedAt where t.url = :url")
    int updateLastCheck(@Param("url") String url, @Param("status") ParseStatus status,
                        @Param("error") String error, @Param("checkedAt") Instant checkedAt);
}
