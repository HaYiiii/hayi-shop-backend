package vn.hayi.shop.payment.application;

import vn.hayi.shop.payment.api.PaymentMethodConfigs.EffectivePaymentMethod;

/** One method's config as the Backoffice reads it; {@code version} 0 until first saved. */
public record PaymentMethodConfigView(EffectivePaymentMethod config, long version) {

}
