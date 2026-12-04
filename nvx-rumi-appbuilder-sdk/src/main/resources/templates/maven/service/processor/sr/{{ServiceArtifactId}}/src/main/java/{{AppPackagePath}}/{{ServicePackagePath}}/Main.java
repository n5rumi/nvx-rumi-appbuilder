package {{AppPackageName}}.{{ServicePackageName}};

import com.neeve.aep.AepEngine;
import com.neeve.aep.AepMessageSender;
import com.neeve.aep.IAepApplicationStateFactory;
import com.neeve.aep.annotations.EventHandler;
import com.neeve.server.app.annotations.AppHAPolicy;
import com.neeve.server.app.annotations.AppInjectionPoint;
import com.neeve.server.app.annotations.AppStateFactoryAccessor;
import com.neeve.sma.MessageView;

import {{AppPackageName}}.{{ServicePackageName}}.state.Repository;
// @sample-begin
import {{AppPackageName}}.roe.{{ServiceClassPrefix}}EchoRequest;
import {{AppPackageName}}.roe.{{ServiceClassPrefix}}EchoResponse;
// @sample-end

@AppHAPolicy(value = AepEngine.HAPolicy.{{ServiceHAModel}})
public class Main {
    private AepEngine _engine;
    private AepMessageSender _messageSender;

    @AppStateFactoryAccessor
    public IAepApplicationStateFactory getStateFactory() {
        return new IAepApplicationStateFactory() {
            @Override
            final public Repository createState(final MessageView view) {
                return Repository.create();
            }
        };
    }

    /**
     * The engine, for what a handler body needs beyond its parameters
     * (scheduling a message, say). State is not one of them: a handler
     * receives the service's {@link Repository} as its second parameter.
     */
    @AppInjectionPoint
    public void setEngine(AepEngine engine) {
        _engine = engine;
    }

    @AppInjectionPoint
    public void setMessageSender(AepMessageSender messageSender) {
        _messageSender = messageSender;
    }
    // @sample-begin

    /**
     * Sample request-reply operation, the {@code echo} operation in this
     * service's api.xml: counts the calls in replicated state and replies. A
     * webservice calls it through this service's generated client, after
     * {@code rumi dev service-client add}; see the app's README.
     *
     * <p>Rumi passes the service's state as the second parameter.
     */
    @EventHandler
    final public void on{{ServiceClassPrefix}}EchoRequest(final {{ServiceClassPrefix}}EchoRequest request,
                                                          final Repository repository) {
        final long count = repository.getCount() + 1;
        repository.setCount(count);

        final {{ServiceClassPrefix}}EchoResponse response = {{ServiceClassPrefix}}EchoResponse.create();
        response.setEcho(request.getText());
        response.setCount(count);
        _messageSender.sendReply(request, response);
    }
    // @sample-end
}
