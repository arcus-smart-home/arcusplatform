/*
 * Copyright 2019 Arcus Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *   http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.iris.notification;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.inject.Inject;
import com.google.inject.multibindings.MapBinder;
import com.google.inject.name.Named;
import com.iris.bootstrap.guice.AbstractIrisModule;
import com.iris.core.platform.PlatformService;
import com.iris.notification.audit.BestEffortNotificationAuditor;
import com.iris.notification.dispatch.Dispatcher;
import com.iris.notification.dispatch.NotificationDispatcher;
import com.iris.notification.message.NotificationMessageRenderer;
import com.iris.notification.message.TemplateMessageRenderer;
import com.iris.notification.provider.ApnsProvider;
import com.iris.notification.provider.GCMProvider;
import com.iris.notification.provider.IVRProvider;
import com.iris.notification.provider.LogProvider;
import com.iris.notification.provider.EmailProvider;
import com.iris.notification.provider.MailgunEmailProvider;
import com.iris.notification.provider.MapNotificationProviderRegistry;
import com.iris.notification.provider.NoopEmailProvider;
import com.iris.notification.provider.NotificationProvider;
import com.iris.notification.provider.NotificationProviderRegistry;
import com.iris.notification.provider.WebhookProvider;
import com.iris.notification.provider.apns.ApnsSender;
import com.iris.notification.provider.apns.NoopApnsSender;
import com.iris.notification.provider.apns.PushyApnsSender;
import com.iris.notification.provider.gcm.GcmSender;
import com.iris.notification.provider.gcm.NoopGcmSender;
import com.iris.notification.retry.BackoffRetryManager;
import com.iris.notification.retry.RetryManager;
import com.iris.notification.retry.RetryProcessor;
import com.iris.notification.retry.ScheduledRetryProcessor;
import com.iris.notification.upstream.IrisUpstreamNotificationResponder;
import com.iris.notification.upstream.UpstreamNotificationResponder;
import com.iris.platform.notification.audit.NotificationAuditor;

public class NotificationModule extends AbstractIrisModule {
   private static final Logger logger = LoggerFactory.getLogger(NotificationModule.class);

   @Inject(optional=true)
   @Named("notificationservice.sender.apns")
   private String apnsSender = "default";

   @Inject(optional=true)
   @Named("notificationservice.sender.email")
   private String emailSender = "mailgun";

    @Override
    protected void configure() {
        bind(Dispatcher.class).to(NotificationDispatcher.class);
        bind(NotificationAuditor.class).to(BestEffortNotificationAuditor.class);
        bind(RetryManager.class).to(BackoffRetryManager.class);
        bind(RetryProcessor.class).to(ScheduledRetryProcessor.class);
        bind(NotificationMessageRenderer.class).to(TemplateMessageRenderer.class);
        bind(NotificationProviderRegistry.class).to(MapNotificationProviderRegistry.class);

        switch (apnsSender) {
        default:
           logger.warn("unknown apns sender implementation {}: using default instead");
           // fall through
           
        case "default":
        case "pushy":
           logger.info("using pushy apns sender");
           bind(ApnsSender.class).to(PushyApnsSender.class);
           break;

        case "noop":
           logger.warn("using noop apns sender");
           bind(ApnsSender.class).to(NoopApnsSender.class);
           break;
        }

        // Android push has no working transport. The only implementation was
        // Smack, which spoke GCM's XMPP protocol (CCS) to gcm.googleapis.com:5235
        // -- an endpoint Google shut down in 2024. There is nothing to choose
        // between, so there is no longer a notificationservice.sender.gcm switch.
        //
        // TODO: reviving Android push means writing a GcmSender against FCM's
        // HTTP v1 API, which is a different protocol with OAuth2 service-account
        // credentials rather than an API key, and a different error vocabulary.
        // GCMProvider, the GCM NotificationMethod and the -gcm.hbs templates are
        // all kept so that only the transport has to be written.
        bind(GcmSender.class).to(NoopGcmSender.class);

        // Mailgun needs email.provider.apikey and email.provider.domain; noop sends
        // no email. Any other value, including "default", which used to mean
        // SendGrid, stops startup rather than sending through a provider the
        // deployment didn't ask for. Binding noop for it keeps that error from
        // being buried under Mailgun's missing settings.
        if ("mailgun".equals(emailSender)) {
           bind(EmailProvider.class).to(MailgunEmailProvider.class);
        } else {
           if ("noop".equals(emailSender)) {
              logger.warn("notificationservice.sender.email is noop: no email will be sent");
           } else {
              addError("notificationservice.sender.email is '%s': set it to mailgun, or to noop to send no email", emailSender);
           }
           bind(EmailProvider.class).to(NoopEmailProvider.class);
        }

        bind(UpstreamNotificationResponder.class).to(IrisUpstreamNotificationResponder.class);
        bind(NotificationService.class).asEagerSingleton();

        MapBinder<String, NotificationProvider> registryBinder = MapBinder.newMapBinder(binder(), String.class, NotificationProvider.class);
        registryBinder.addBinding("LOG").to(LogProvider.class);
        registryBinder.addBinding("GCM").to(GCMProvider.class);
        registryBinder.addBinding("APNS").to(ApnsProvider.class);
        registryBinder.addBinding("EMAIL").to(EmailProvider.class);
        registryBinder.addBinding("IVR").to(IVRProvider.class);
        registryBinder.addBinding("WEBHOOK").to(WebhookProvider.class);
    }
}

