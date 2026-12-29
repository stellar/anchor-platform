package org.stellar.anchor.platform.service;

import static java.util.function.Function.identity;
import static java.util.stream.Collectors.toList;
import static java.util.stream.Collectors.toMap;
import static org.stellar.anchor.api.rpc.method.RpcMethod.GET_TRANSACTION;
import static org.stellar.anchor.util.Log.debugF;
import static org.stellar.anchor.util.Log.errorEx;
import static org.stellar.anchor.util.Log.infoF;

import java.util.List;
import java.util.Map;
import org.springframework.dao.OptimisticLockingFailureException;
import org.stellar.anchor.api.exception.AnchorException;
import org.stellar.anchor.api.exception.BadRequestException;
import org.stellar.anchor.api.exception.NotFoundException;
import org.stellar.anchor.api.exception.rpc.InternalErrorException;
import org.stellar.anchor.api.exception.rpc.MethodNotFoundException;
import org.stellar.anchor.api.exception.rpc.RpcException;
import org.stellar.anchor.api.rpc.RpcRequest;
import org.stellar.anchor.api.rpc.RpcResponse;
import org.stellar.anchor.api.rpc.method.RpcMethod;
import org.stellar.anchor.platform.config.RpcConfig;
import org.stellar.anchor.platform.rpc.RpcMethodHandler;
import org.stellar.anchor.platform.utils.RpcUtil;
import org.stellar.sdk.exception.NetworkException;

public class RpcService {

  private final Map<RpcMethod, RpcMethodHandler<?>> rpcMethodHandlerMap;
  private final RpcConfig rpcConfig;

  public RpcService(List<RpcMethodHandler<?>> rpcMethodHandlers, RpcConfig rpcConfig) {
    this.rpcMethodHandlerMap =
        rpcMethodHandlers.stream().collect(toMap(RpcMethodHandler::getRpcMethod, identity()));
    this.rpcConfig = rpcConfig;
  }

  public List<RpcResponse> handle(List<RpcRequest> rpcRequests) {
    if (rpcRequests.size() > rpcConfig.getBatchSizeLimit()) {
      return List.of(RpcUtil.getRpcBatchLimitErrorResponse(rpcConfig.getBatchSizeLimit()));
    }

    return rpcRequests.stream()
        .map(
            rc -> {
              final Object rpcId = rc.getId();
              try {
                RpcUtil.validateRpcRequest(rc);
                return RpcUtil.getRpcSuccessResponse(rpcId, processRpcCall(rc));
              } catch (RpcException ex) {
                errorEx(
                    String.format(
                        "An RPC error occurred while processing an RPC request with method[%s] and id[%s]",
                        rc.getMethod(), rpcId),
                    ex);
                return RpcUtil.getRpcErrorResponse(rc, ex);
              } catch (BadRequestException ex) {
                return RpcUtil.getRpcErrorResponse(rc, ex);
              } catch (NotFoundException ex) {
                if (GET_TRANSACTION.toString().equals(rc.getMethod())) {
                  // A wallet can cause this through SEP-12, so it is not a server error.
                  infoF(
                      "RPC request with method[{}] and id[{}]: {}",
                      rc.getMethod(),
                      rpcId,
                      ex.getMessage());
                } else {
                  logInternalError(rc, ex);
                }
                return RpcUtil.getRpcErrorResponse(rc, new InternalErrorException(ex.getMessage()));
              } catch (OptimisticLockingFailureException ex) {
                errorEx(
                    String.format(
                        "Concurrent modification detected while processing RPC request with method[%s] and id[%s]",
                        rc.getMethod(), rpcId),
                    ex);
                return RpcUtil.getRpcErrorResponse(
                    rc,
                    new InternalErrorException(
                        "Transaction was modified by another request. Please re-read the transaction state and retry if appropriate."));
              } catch (NetworkException ex) {
                var message =
                    ex.getMessage() + " Code: " + ex.getCode() + " , body: " + ex.getBody();
                errorEx(
                    String.format(
                        "Error response received from Horizon while processing an RPC request with method[%s] and id[%s] with message [%s]",
                        rc.getMethod(), rpcId, message),
                    ex);
                return RpcUtil.getRpcErrorResponse(rc, new InternalErrorException(message));
              } catch (Exception ex) {
                logInternalError(rc, ex);
                return RpcUtil.getRpcErrorResponse(rc, new InternalErrorException(ex.getMessage()));
              }
            })
        .collect(toList());
  }

  private static void logInternalError(RpcRequest rpcCall, Exception ex) {
    errorEx(
        String.format(
            "An internal error occurred while processing an RPC request with method[%s] and id[%s]",
            rpcCall.getMethod(), rpcCall.getId()),
        ex);
  }

  private Object processRpcCall(RpcRequest rpcCall) throws AnchorException {
    debugF("Started processing of RPC request with method[{}]", rpcCall.getMethod());
    RpcMethodHandler<?> rpcMethodHandler =
        rpcMethodHandlerMap.get(RpcMethod.from(rpcCall.getMethod()));
    if (rpcMethodHandler == null) {
      throw new MethodNotFoundException(
          String.format("RPC method[%s] handler is not found", rpcCall.getMethod()));
    }
    return rpcMethodHandler.handle(rpcCall.getParams());
  }
}
