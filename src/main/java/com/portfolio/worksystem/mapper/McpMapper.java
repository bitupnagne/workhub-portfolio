package com.portfolio.worksystem.mapper;

import com.portfolio.worksystem.model.McpAccessToken;
import com.portfolio.worksystem.model.McpToolCall;
import java.time.LocalDateTime;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

@Mapper
public interface McpMapper {
    void insertToken(McpAccessToken token);
    McpAccessToken findActiveToken(@Param("tokenHash") String tokenHash, @Param("now") LocalDateTime now);
    List<McpAccessToken> findTokensByUser(@Param("userId") Long userId);
    int countActiveTokens(@Param("userId") Long userId, @Param("now") LocalDateTime now);
    void markTokenUsed(@Param("id") Long id, @Param("now") LocalDateTime now);
    int revokeToken(@Param("id") Long id, @Param("userId") Long userId, @Param("now") LocalDateTime now);

    void insertToolCall(McpToolCall call);
    List<McpToolCall> findRecentToolCalls(@Param("userId") Long userId, @Param("limit") int limit);
}
