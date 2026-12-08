package com.metrosafepath.mapper;

import com.metrosafepath.model.entity.CalendarDate;
import com.metrosafepath.model.entity.CalendarEntry;
import org.apache.ibatis.annotations.Mapper;

import java.util.List;

/**
 * 运营日历 Mapper（日历层）
 */
@Mapper
public interface CalendarMapper {

    List<CalendarEntry> findAll();

    List<CalendarDate> findAllDates();
}
