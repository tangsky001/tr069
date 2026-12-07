/**
 * @author: tangsky001
 * @date:   2026年11月15日 上午3:04:04.517
 *
 */

package com.PilotACS.common.exception;

import com.PilotACS.common.log.Logs;
import com.PilotACS.common.result.Result;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.validation.BindException;
import org.springframework.validation.FieldError;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

import java.util.UUID;

/** 全局异常处理 */
@RestControllerAdvice
public class GlobalExceptionHandler {

    @ExceptionHandler(BusinessException.class)
    public Result<Void> handleBusiness(BusinessException e) {
        return Result.fail(e.getCode(), e.getMessage());
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public Result<Void> handleValid(MethodArgumentNotValidException e) {
        FieldError fe = e.getBindingResult().getFieldError();
        String msg = fe == null ? "参数校验失败" : fe.getField() + " " + fe.getDefaultMessage();
        return Result.fail(400, msg);
    }

    @ExceptionHandler({
            MissingServletRequestParameterException.class,
            MethodArgumentTypeMismatchException.class,
            HttpMessageNotReadableException.class,
            BindException.class,
            IllegalArgumentException.class
    })
    public Result<Void> handleBadRequest(Exception e) {
        Logs.warn(Logs.Module.EXCEPTION, "请求参数错误", "原因", e.getMessage());
        if (e instanceof IllegalArgumentException) {
            return Result.fail(400, e.getMessage() == null || e.getMessage().isBlank() ? "请求参数错误" : e.getMessage());
        }
        if (e instanceof MissingServletRequestParameterException msrp) {
            return Result.fail(400, "缺少必填参数: " + msrp.getParameterName());
        }
        if (e instanceof MethodArgumentTypeMismatchException matm) {
            return Result.fail(400, "参数格式错误: " + matm.getName());
        }
        return Result.fail(400, "请求参数格式错误");
    }

    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    public Result<Void> handleMethodNotAllowed(HttpRequestMethodNotSupportedException e) {
        Logs.warn(Logs.Module.EXCEPTION, "不支持的请求方法", "方法", e.getMethod());
        return Result.fail(405, "不支持的请求方法: " + e.getMethod());
    }

    @ExceptionHandler(NoResourceFoundException.class)
    public Result<Void> handleNotFound(NoResourceFoundException e,
                                       jakarta.servlet.http.HttpServletRequest request,
                                       jakarta.servlet.http.HttpServletResponse response) {
        Logs.warn(Logs.Module.EXCEPTION, "请求了不存在的资源", "路径", e.getResourcePath());
        response.setHeader("Cache-Control", "no-store");
        if (!request.getRequestURI().startsWith("/api/")) {
            response.setStatus(jakarta.servlet.http.HttpServletResponse.SC_NOT_FOUND);
        }
        return Result.fail(404, "资源不存在: " + e.getResourcePath());
    }

    @ExceptionHandler(Exception.class)
    public Result<Void> handleOther(Exception e) {
        String traceId = UUID.randomUUID().toString().substring(0, 8);
        Logs.error(Logs.Module.EXCEPTION, "系统异常", e, "traceId", traceId);
        return Result.fail("系统异常，请稍后重试（定位号：" + traceId + "）");
    }
}
