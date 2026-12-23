package com.option.domain.user.repository

import com.option.domain.user.entity.User
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Query

interface UserRepository : JpaRepository<User, Long> {
    fun findByEmail(email: String): User?

    fun existsByEmail(email: String): Boolean

    // @Lock은 Hibernate 버전에 따라 FOR NO KEY UPDATE가 되어 계좌 개설의 FOR KEY SHARE를 막지 못한다
    @Query(value = "select id from users where id = :id for update", nativeQuery = true)
    fun lockForWithdraw(id: Long): Long?
}
