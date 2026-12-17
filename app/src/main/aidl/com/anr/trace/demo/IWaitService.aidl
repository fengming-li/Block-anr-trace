package com.anr.trace.demo;

import com.anr.trace.demo.IUiAckCallback;

interface IWaitService {
    boolean requestClientAck(IUiAckCallback callback);
}
