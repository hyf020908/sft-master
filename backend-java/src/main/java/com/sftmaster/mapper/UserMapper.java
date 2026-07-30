package com.sftmaster.mapper;
import java.util.Map;
import org.apache.ibatis.annotations.*;
@Mapper
public interface UserMapper {
 @Select("select * from users where id=#{id}") Map<String,Object> findById(long id);
 @Select("select count(*) from users where id=#{id}") int exists(long id);
}
