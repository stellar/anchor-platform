### Withdraw

This diagram illustrates the withdraw flow. The flow starts after the user has authenticated with the anchor via SEP-10. The example here shows the user withdrawing funds to their bank account, but the flow is similar for other withdrawal methods. The `withdraw-exchange` flow works similarly, but the Platform will additionally verify the quote requested. Without a quote, the fee and the amount out are 0 until the Anchor sets them with `request_onchain_funds`.

For more information on the withdraw flow, see the [SEP-6](https://github.com/stellar/stellar-protocol/blob/master/ecosystem/sep-0006.md) specification.

The Anchor updates the transaction with the JSON-RPC methods of the Platform API (`POST /`). The older
`PATCH /transactions` endpoint is deprecated.

By default the Platform generates the memo and uses the distribution account of the asset. With
`sep6.deposit_info_generator_type: none`, the Anchor sends the destination account and memo in `request_onchain_funds`.

```mermaid
sequenceDiagram
  participant User
  participant Wallet
  participant Platform
  participant Stellar
  participant Anchor
  participant Bank

  Wallet->>+Platform: GET /withdraw
  Platform->>Platform: Creates withdraw transaction with id abcd-1234 with status incomplete
  Platform-->>-Wallet: Returns withdraw response with id abcd-1234
  Platform-)Anchor: Sends an event callback with type transaction_created and transaction id abcd-1234
  loop until status is pending_user_transfer_start
    Anchor->>Anchor: Evaluates whether additional KYC/financial account information is required
    alt requires additional KYC or financial account information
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
    else no additional KYC or financial account information required
      Anchor->>+Platform: RPC request_onchain_funds for abcd-1234 with the amounts
      Platform->>Platform: Updates the transaction status to pending_user_transfer_start
      Platform-->>-Anchor: Returns success response
    end
  end
  Platform-)Wallet: Sends an event callback with type transaction_status_changed
  Wallet->>+Stellar: Submits payment transaction to the Anchor's Stellar account
  Stellar-->>-Wallet: Returns success response
  Stellar-)Platform: Receives a payment transaction from the user
  Platform->>Platform: Updates the transaction status to pending_anchor
  Platform-)Anchor: Sends an event callback with type transaction_status_changed
  Anchor->>+Bank: Sends a payment transaction to the user's bank account
  Bank-->>-Anchor: Returns success response
  Anchor->>+Platform: RPC notify_offchain_funds_sent for abcd-1234
  Platform->>Platform: Updates the transaction status to completed
  Platform-->>-Anchor: Returns success response
  Platform-)Wallet: Sends an event callback with type transaction_status_changed
  Wallet->>User: Notifies user that withdraw is complete
```
