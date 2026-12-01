package vn.hayi.shop.order.domain;

import java.util.UUID;

import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import vn.hayi.shop.shared.id.UuidV7;

/** A chosen option of an Order item, with its name and price as sold (ERD 07). Immutable. */
@Entity
@Table(name = "ord_order_item_option")
public class OrderItemOption {

	@Id
	private UUID id;

	private UUID optionGroupId;

	private String optionGroupNameSnapshot;

	private UUID optionItemId;

	private String optionItemNameSnapshot;

	private long extraPrice;

	protected OrderItemOption() {
	}

	public static OrderItemOption of(UUID optionGroupId, String optionGroupName, UUID optionItemId,
			String optionItemName, long extraPrice) {
		OrderItemOption option = new OrderItemOption();
		option.id = UuidV7.generate();
		option.optionGroupId = optionGroupId;
		option.optionGroupNameSnapshot = optionGroupName;
		option.optionItemId = optionItemId;
		option.optionItemNameSnapshot = optionItemName;
		option.extraPrice = extraPrice;
		return option;
	}

	public UUID getOptionItemId() {
		return this.optionItemId;
	}

	public String getOptionGroupName() {
		return this.optionGroupNameSnapshot;
	}

	public String getOptionItemName() {
		return this.optionItemNameSnapshot;
	}

	public long getExtraPrice() {
		return this.extraPrice;
	}

}
