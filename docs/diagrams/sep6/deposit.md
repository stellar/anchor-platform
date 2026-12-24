### Deposit

This diagram illustrates how Anchors can provide deposit instructions to a user asynchronously. The flow starts after the user has authenticated with the anchor via SEP-10. The example here requires the user deposits fund to the Anchor's bank account, but the flow is similar for other deposit methods. The `deposit-exchange` flow works similarly, but the Platform will additionally verify the quote requested. Without a quote, the fee and the amount out are 0 until the Anchor sets them with `request_offchain_funds`.

For more information on the deposit flow, see the [SEP-6](https://github.com/stellar/stellar-protocol/blob/master/ecosystem/sep-0006.md) specification.

The Anchor updates the transaction with the JSON-RPC methods of the Platform API (`POST /`). The older
`PATCH /transactions` endpoint is deprecated.

```mermaid
sequenceDiagram
  participant Bank
  participant User
  participant Wallet
  participant Platform
  participant Stellar
  participant Anchor

  Wallet->>+Platform: GET /deposit
  Platform->>Platform: Creates deposit transaction with id abcd-1234 with status incomplete
  Platform-->>-Wallet: Returns deposit response with id abcd-1234 and deposit instructions omitted
  Platform-)Anchor: Sends an event callback with type transaction_created and transaction id abcd-1234
  loop until status is pending_user_transfer_start
    Anchor->>Anchor: Evaluates whether additional KYC is required
    alt requires additional KYC
      Anchor->>+Platform: RPC notify_customer_info_updated for abcd-1234 with customer_id
      Platform->>+Anchor: GET /customer
      Anchor-->>-Platform: Returns the customer with status NEEDS_INFO
      Platform->>Platform: Updates the transaction status to pending_customer_info_update
      Platform-->>-Anchor: Returns success response
      Platform-)Wallet: Sends an event callback with type transaction_status_changed
      Wallet->>+Platform: GET [SEP-12]/customer to read the missing fields
      Platform-->>-Wallet: Returns the missing fields
      Wallet->>User: Prompts user to update customer fields
      Wallet->>+Platform: PUT [SEP-12]/customer to provide updated customer fields
      Platform-->>-Wallet: Returns success response
      Platform-)Anchor: Sends an event callback with type customer_updated
    else no additional KYC required
      Anchor->>+Platform: RPC request_offchain_funds for abcd-1234 with the amounts and deposit instructions
      Platform->>Platform: Updates the transaction status to pending_user_transfer_start
      Platform-->>-Anchor: Returns success response
    end
  end
  Platform-)Wallet: Sends an event callback with type transaction_status_changed and deposit instructions
  Wallet->>User: Prompts user to send funds using deposit instructions
  User->>Bank: Sends off-chain funds to Anchor's bank account
  loop until funds received
    Anchor->>+Bank: Polls bank account for funds
    Bank-->>-Anchor: Returns whether funds were received
  end
  Anchor->>+Platform: RPC notify_offchain_funds_received for abcd-1234
  Platform->>Platform: Updates the transaction status to pending_anchor
  Platform-->>-Anchor: Returns success response
  Platform-)Wallet: Sends an event callback with type transaction_status_changed
  Anchor->>+Stellar: Submits payment transaction to the user's account
  Stellar-->>-Anchor: Returns success response
  Anchor->>+Platform: RPC notify_onchain_funds_sent for abcd-1234 with the Stellar transaction id
  Platform->>Platform: Updates the transaction status to completed
  Platform-->>-Anchor: Returns success response
  Platform-)Wallet: Sends an event callback with type transaction_status_changed
  Wallet->>User: Notifies user that deposit is complete
```
